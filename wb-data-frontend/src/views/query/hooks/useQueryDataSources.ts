import { useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { getDataSourceById, getDataSourcePage, type DataSource } from '../../../api/datasource';
import { useDebouncedValue } from '../../../hooks/useDebouncedValue';
import { DS_PAGE_SIZE } from '../queryConstants';
import {
    DEFAULT_DATASOURCE_STORAGE_KEY,
    getScopedStorageKey,
    getStoredDefaultDataSourceId,
    getStoredLastDataSourceId,
    LAST_DATASOURCE_STORAGE_KEY,
    shouldPreferDefaultDataSourceOnMount,
} from '../storageUtils';

function isAuthorizationOrMissingError(error: unknown): boolean {
    const err = error as { response?: { status?: number }; status?: number; message?: string } | null;
    const status = err?.response?.status ?? err?.status;
    if (status === 403 || status === 404) return true;
    const message = err?.message ?? '';
    return /\b40[34]\b|not found|不存在|无权限/i.test(message);
}

export interface DataSourceSelectionIntent {
    epoch: number;
    dsId: string;
    connectionDefault?: string;
    preferredDatabase?: string;
    ignoreRemembered: boolean;
}

interface UseQueryDataSourcesParams {
    groupId: number | undefined;
    onBeforeDataSourceChange?: (nextDataSourceId: string, isSwitch: boolean) => void;
}

function persistStorageValue(key: string, value: string) {
    try {
        if (value) {
            localStorage.setItem(key, value);
        } else {
            localStorage.removeItem(key);
        }
    } catch {
        /* ignore */
    }
}

export function useQueryDataSources({
    groupId,
    onBeforeDataSourceChange,
}: UseQueryDataSourcesParams) {
    const [selectedDsId, setSelectedDsId] = useState('');
    const [selectedDs, setSelectedDs] = useState<DataSource | null>(null);
    const [preferredFetchedDs, setPreferredFetchedDs] = useState<DataSource | null>(null);
    const [defaultDsId, setDefaultDsId] = useState(() => getStoredDefaultDataSourceId(groupId));
    const [lastDsId, setLastDsId] = useState(() => getStoredLastDataSourceId(groupId));
    const [dsKeyword, setDsKeyword] = useState('');
    const debouncedDsKeyword = useDebouncedValue(dsKeyword, 300);

    const prevGroupIdRef = useRef(groupId);
    const preferDefaultDataSourceOnMountRef = useRef(shouldPreferDefaultDataSourceOnMount());
    const selectionEpochRef = useRef(0);
    const [selectionIntent, setSelectionIntent] = useState<DataSourceSelectionIntent>({
        epoch: 0,
        dsId: '',
        connectionDefault: undefined,
        ignoreRemembered: false,
    });

    const preferredStoredDataSourceId = useMemo(() => (
        preferDefaultDataSourceOnMountRef.current
            ? (defaultDsId || lastDsId)
            : (lastDsId || defaultDsId)
    ), [defaultDsId, lastDsId]);

    const dataSourcesQuery = useInfiniteQuery({
        queryKey: ['query', 'dataSources', groupId, debouncedDsKeyword],
        initialPageParam: 1,
        queryFn: ({ pageParam }) => getDataSourcePage({
            page: pageParam,
            size: DS_PAGE_SIZE,
            keyword: debouncedDsKeyword,
            groupId,
        }),
        getNextPageParam: (lastPage, allPages) => {
            if (lastPage.pages) {
                return lastPage.current < lastPage.pages ? lastPage.current + 1 : undefined;
            }
            return lastPage.records.length === DS_PAGE_SIZE ? allPages.length + 1 : undefined;
        },
    });

    const pagedDataSources = useMemo(() => {
        if (!dataSourcesQuery.data) return [];
        const seen = new Set<number>();
        const list: DataSource[] = [];
        for (const page of dataSourcesQuery.data.pages) {
            for (const item of page.records) {
                if (!seen.has(item.id)) {
                    seen.add(item.id);
                    list.push(item);
                }
            }
        }
        return list;
    }, [dataSourcesQuery.data]);

    const dataSources = useMemo(() => {
        if (!preferredFetchedDs || pagedDataSources.some((item) => item.id === preferredFetchedDs.id)) {
            return pagedDataSources;
        }
        return [preferredFetchedDs, ...pagedDataSources];
    }, [pagedDataSources, preferredFetchedDs]);

    const applySelectedDataSource = useCallback((
        dataSourceId: string,
        option?: DataSource | null,
        selectionOptions?: { preferredDatabase?: string },
    ) => {
        const switchingDataSource = Boolean(selectedDsId) && Boolean(dataSourceId) && dataSourceId !== selectedDsId;
        const resolvedOption = option
            ?? dataSources.find((ds) => String(ds.id) === dataSourceId)
            ?? (selectedDs && String(selectedDs.id) === dataSourceId ? selectedDs : null)
            ?? null;

        selectionEpochRef.current += 1;
        setSelectionIntent({
            epoch: selectionEpochRef.current,
            dsId: dataSourceId,
            connectionDefault: resolvedOption?.databaseName,
            preferredDatabase: selectionOptions?.preferredDatabase?.trim() || undefined,
            ignoreRemembered: switchingDataSource,
        });

        onBeforeDataSourceChange?.(dataSourceId, switchingDataSource);

        setSelectedDsId(dataSourceId);
        setDsKeyword('');
        setSelectedDs(dataSourceId ? resolvedOption : null);
        if (dataSourceId) {
            setLastDsId(dataSourceId);
            persistStorageValue(getScopedStorageKey(LAST_DATASOURCE_STORAGE_KEY, groupId), dataSourceId);
        }
    }, [dataSources, groupId, onBeforeDataSourceChange, selectedDs, selectedDsId]);

    const hasPreferredInList = useMemo(
        () => Boolean(preferredStoredDataSourceId) && dataSources.some((ds) => String(ds.id) === preferredStoredDataSourceId),
        [dataSources, preferredStoredDataSourceId],
    );
    const numericPreferredId = Number(preferredStoredDataSourceId);
    const shouldFetchPreferredById = !selectedDsId
        && !dataSourcesQuery.isLoading
        && !hasPreferredInList
        && Number.isFinite(numericPreferredId)
        && numericPreferredId > 0;

    const preferredDsQuery = useQuery({
        queryKey: ['query', 'preferredDataSource', groupId, numericPreferredId],
        queryFn: () => getDataSourceById(numericPreferredId, groupId),
        enabled: shouldFetchPreferredById,
        retry: false,
    });

    // Apply preferred stored datasource when already present in the loaded list
    useEffect(() => {
        if (selectedDsId || !preferredStoredDataSourceId) return;
        const matched = dataSources.find((ds) => String(ds.id) === preferredStoredDataSourceId);
        if (matched) {
            applySelectedDataSource(preferredStoredDataSourceId, matched);
        }
    }, [applySelectedDataSource, dataSources, preferredStoredDataSourceId, selectedDsId]);

    // Apply preferred datasource fetched by id
    useEffect(() => {
        if (selectedDsId || !shouldFetchPreferredById || !preferredDsQuery.data) return;
        setPreferredFetchedDs(preferredDsQuery.data);
        applySelectedDataSource(String(preferredDsQuery.data.id), preferredDsQuery.data);
    }, [applySelectedDataSource, preferredDsQuery.data, selectedDsId, shouldFetchPreferredById]);

    // Clear stale stored preference only on definite 403/404 responses (preserve on transient errors)
    useEffect(() => {
        if (!shouldFetchPreferredById || !preferredDsQuery.isError) return;
        if (!isAuthorizationOrMissingError(preferredDsQuery.error)) return;
        if (defaultDsId === preferredStoredDataSourceId) {
            setDefaultDsId('');
            persistStorageValue(getScopedStorageKey(DEFAULT_DATASOURCE_STORAGE_KEY, groupId), '');
            try {
                if (localStorage.getItem(DEFAULT_DATASOURCE_STORAGE_KEY) === preferredStoredDataSourceId) {
                    localStorage.removeItem(DEFAULT_DATASOURCE_STORAGE_KEY);
                }
            } catch {
                /* ignore */
            }
        }
        if (lastDsId === preferredStoredDataSourceId) {
            setLastDsId('');
            persistStorageValue(getScopedStorageKey(LAST_DATASOURCE_STORAGE_KEY, groupId), '');
            try {
                if (localStorage.getItem(LAST_DATASOURCE_STORAGE_KEY) === preferredStoredDataSourceId) {
                    localStorage.removeItem(LAST_DATASOURCE_STORAGE_KEY);
                }
            } catch {
                /* ignore */
            }
        }
    }, [
        defaultDsId,
        groupId,
        lastDsId,
        preferredDsQuery.error,
        preferredDsQuery.isError,
        preferredStoredDataSourceId,
        shouldFetchPreferredById,
    ]);

    // Sync matched selectedDs or auto-select sole datasource
    useEffect(() => {
        if (selectedDsId) {
            const matched = dataSources.find((ds) => String(ds.id) === selectedDsId);
            if (
                matched
                && (
                    !selectedDs
                    || String(selectedDs.id) !== selectedDsId
                    || Boolean(selectedDs.queryReadOnly) !== Boolean(matched.queryReadOnly)
                    || selectedDs.name !== matched.name
                    || selectedDs.updatedAt !== matched.updatedAt
                )
            ) {
                setSelectedDs(matched);
            }
            return;
        }
        if (dataSourcesQuery.isLoading) return;
        if (shouldFetchPreferredById && preferredDsQuery.isFetching) return;
        if (dsKeyword.trim() || dataSources.length === 0) return;

        if (preferredStoredDataSourceId) {
            const preferred = dataSources.find((ds) => String(ds.id) === preferredStoredDataSourceId);
            if (preferred) {
                applySelectedDataSource(String(preferred.id), preferred);
                return;
            }
        }
        if (dataSources.length === 1) {
            applySelectedDataSource(String(dataSources[0].id), dataSources[0]);
        }
    }, [
        applySelectedDataSource,
        dataSources,
        dataSourcesQuery.isLoading,
        dsKeyword,
        preferredDsQuery.isFetching,
        preferredStoredDataSourceId,
        selectedDs,
        selectedDsId,
        shouldFetchPreferredById,
    ]);

    // Reset datasource state cleanly when project group switches
    useEffect(() => {
        if (prevGroupIdRef.current === groupId) {
            return;
        }
        prevGroupIdRef.current = groupId;
        selectionEpochRef.current += 1;
        setSelectionIntent({
            epoch: selectionEpochRef.current,
            dsId: '',
            connectionDefault: undefined,
            ignoreRemembered: true,
        });
        onBeforeDataSourceChange?.('', true);
        setSelectedDsId('');
        setSelectedDs(null);
        setPreferredFetchedDs(null);
        setDsKeyword('');
        setDefaultDsId(getStoredDefaultDataSourceId(groupId));
        setLastDsId(getStoredLastDataSourceId(groupId));
    }, [groupId, onBeforeDataSourceChange]);

    const loadingDs = dataSourcesQuery.isFetching && !dataSourcesQuery.isFetchingNextPage;
    const loadingDsMore = dataSourcesQuery.isFetchingNextPage;
    const dsHasMore = Boolean(dataSourcesQuery.hasNextPage);
    const { fetchNextPage: fetchNextDataSourcesPage } = dataSourcesQuery;

    const loadMoreDataSources = useCallback(() => {
        if (loadingDs || loadingDsMore || !dsHasMore) return;
        void fetchNextDataSourcesPage();
    }, [dsHasMore, fetchNextDataSourcesPage, loadingDs, loadingDsMore]);

    const toggleDefaultDataSource = useCallback(() => {
        if (!selectedDsId) return;
        const nextDefault = defaultDsId === selectedDsId ? '' : selectedDsId;
        setDefaultDsId(nextDefault);
        persistStorageValue(getScopedStorageKey(DEFAULT_DATASOURCE_STORAGE_KEY, groupId), nextDefault);
    }, [defaultDsId, groupId, selectedDsId]);

    const getActiveDataSource = useCallback(() => {
        if (selectedDs && String(selectedDs.id) === selectedDsId) return selectedDs;
        return dataSources.find((item) => String(item.id) === selectedDsId) ?? null;
    }, [dataSources, selectedDs, selectedDsId]);

    const updateSelectedDsDefaultDatabase = useCallback((dsId: string, databaseName: string, dsDetail?: DataSource | null) => {
        if (!databaseName) return;
        setSelectedDs((prev) => {
            if (prev && String(prev.id) === dsId) {
                return prev.databaseName === databaseName ? prev : { ...prev, databaseName };
            }
            return dsDetail ?? prev;
        });
    }, []);

    const selectedDsOption = useMemo(() => {
        if (!selectedDs) return null;
        return { label: selectedDs.name, value: String(selectedDs.id), type: selectedDs.type, raw: selectedDs };
    }, [selectedDs]);

    const dataSourceOptions = useMemo(() => {
        const base = dataSources.map((ds) => ({ label: ds.name, value: String(ds.id), type: ds.type, raw: ds }));
        if (!selectedDs || base.some((opt) => opt.value === String(selectedDs.id))) {
            return base;
        }
        return [{ label: selectedDs.name, value: String(selectedDs.id), type: selectedDs.type, raw: selectedDs }, ...base];
    }, [dataSources, selectedDs]);

    return {
        dataSources,
        selectedDsId,
        selectedDs,
        defaultDsId,
        dsKeyword,
        loadingDs,
        loadingDsMore,
        dsHasMore,
        selectedDsOption,
        dataSourceOptions,
        selectionIntent,
        setDsKeyword,
        applySelectedDataSource,
        loadMoreDataSources,
        toggleDefaultDataSource,
        getActiveDataSource,
        updateSelectedDsDefaultDatabase,
    };
}

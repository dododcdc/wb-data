import { useMutation, useQuery, useQueryClient, type QueryKey } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { useSearchParams } from 'react-router-dom';

import type { ParameterGroupReferences, ParameterGroupSummary } from '../../api/parameterGroups';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../utils/error';

export const PARAMETER_PAGE_DEFAULT_SIZE = 20;

export function parsePositiveIntegerParam(value: string | null, fallback: number) {
    const parsed = Number(value);
    return Number.isInteger(parsed) && parsed > 0 ? parsed : fallback;
}

interface UseParameterGroupManagerOptions {
    referencesQueryKeyPrefix: readonly unknown[];
    fetchReferences: (id: number) => Promise<ParameterGroupReferences>;
    archiveGroup: (target: ParameterGroupSummary) => Promise<unknown>;
    restoreGroup: (target: ParameterGroupSummary) => Promise<unknown>;
    invalidateQueryKeys: QueryKey[];
    archiveErrorFallback: string;
    extraResetOnCleanUrlParams?: string[];
    getSuccessMessage?: (target: ParameterGroupSummary) => string | null;
}

/**
 * 复用项目组参数组与公共参数组页面的 URL 分页检索、创建/编辑/预览/归档弹窗与状态变更编排。
 */
export function useParameterGroupManager(options: UseParameterGroupManagerOptions) {
    const queryClient = useQueryClient();
    const { showSuccess } = useOperationFeedback();
    const [searchParams, setSearchParams] = useSearchParams();
    const [dialogOpen, setDialogOpen] = useState(false);
    const [editingId, setEditingId] = useState<number | null>(null);
    const [previewTarget, setPreviewTarget] = useState<ParameterGroupSummary | null>(null);
    const [actionTarget, setActionTarget] = useState<ParameterGroupSummary | null>(null);
    const [keywordInput, setKeywordInput] = useState(searchParams.get('keyword') ?? '');
    const [actionError, setActionError] = useState('');

    const keyword = searchParams.get('keyword')?.trim() || undefined;
    const currentPage = parsePositiveIntegerParam(searchParams.get('page'), 1);
    const pageSize = parsePositiveIntegerParam(searchParams.get('size'), PARAMETER_PAGE_DEFAULT_SIZE);
    const statusValue = searchParams.get('status');
    const status: 'ACTIVE' | 'ARCHIVED' | undefined =
        statusValue === 'ACTIVE' || statusValue === 'ARCHIVED' ? statusValue : undefined;

    useEffect(() => {
        setKeywordInput(keyword ?? '');
    }, [keyword]);

    useEffect(() => {
        const normalized = keywordInput.trim();
        if (normalized === (keyword ?? '')) return;
        const timer = window.setTimeout(() => {
            const next = new URLSearchParams(searchParams);
            if (normalized) next.set('keyword', normalized);
            else next.delete('keyword');
            next.delete('page');
            setSearchParams(next, { replace: true });
        }, 350);
        return () => window.clearTimeout(timer);
    }, [keyword, keywordInput, searchParams, setSearchParams]);

    const patchSearchParams = (mutate: (next: URLSearchParams) => void) => {
        const next = new URLSearchParams(searchParams);
        mutate(next);
        if (next.get('page') === '1') next.delete('page');
        if (next.get('size') === String(PARAMETER_PAGE_DEFAULT_SIZE)) next.delete('size');
        if (!next.get('status')) next.delete('status');
        options.extraResetOnCleanUrlParams?.forEach((key) => {
            if (!next.get(key)) next.delete(key);
        });
        setSearchParams(next);
    };

    const archivingTarget = actionTarget?.status === 'ACTIVE' ? actionTarget : null;
    const referencesQuery = useQuery({
        queryKey: [...options.referencesQueryKeyPrefix, archivingTarget?.id],
        queryFn: () => options.fetchReferences(archivingTarget!.id),
        enabled: archivingTarget != null,
        staleTime: 30_000,
    });

    const actionMutation = useMutation({
        mutationFn: (target: ParameterGroupSummary) =>
            target.status === 'ACTIVE' ? options.archiveGroup(target) : options.restoreGroup(target),
        onSuccess: (_res, target) => {
            setActionTarget(null);
            setActionError('');
            const message = options.getSuccessMessage?.(target);
            if (message) {
                showSuccess(message);
            }
            options.invalidateQueryKeys.forEach((key) => {
                void queryClient.invalidateQueries({ queryKey: key });
            });
        },
        onError: (cause) => {
            setActionError(getErrorMessage(cause, options.archiveErrorFallback));
        },
    });

    const openCreateDialog = () => {
        setEditingId(null);
        setDialogOpen(true);
    };

    const openEditDialog = (record: ParameterGroupSummary) => {
        setEditingId(record.id);
        setDialogOpen(true);
    };

    return {
        queryClient,
        showSuccess,
        searchParams,
        patchSearchParams,
        keyword,
        keywordInput,
        setKeywordInput,
        currentPage,
        pageSize,
        status,
        dialogOpen,
        setDialogOpen,
        editingId,
        openCreateDialog,
        openEditDialog,
        previewTarget,
        setPreviewTarget,
        actionTarget,
        setActionTarget,
        actionError,
        referencesQuery,
        actionMutation,
    };
}

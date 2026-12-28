import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
    getOfflineRepoTree,
    getOfflineRepoTreeChildren,
    type OfflineFlowDocument,
    type OfflineRepoTreeNode,
    type OfflineRepoTreeResponse,
} from '../../../api/offline';
import { useAuthStore } from '../../../utils/auth';
import {
    getAncestorFolderApiPaths,
    indexNodesByTreePath,
    mergeRepoTreeChildren,
    normalizeFolderApiPath,
    prependRecentFlowNode,
    updateRepoTreeFlowStatus,
} from './repoTreePaths';

export interface RefreshDirectoriesOptions {
    removePrefixes?: readonly string[];
    includeRecent?: boolean;
    revealPath?: string;
    silent?: boolean;
}

interface UseOfflineRepoTreeParams {
    groupId: number | null;
    activeFlowPath?: string | null;
    savedDocument?: OfflineFlowDocument;
    showError: (error: unknown, title: string, fallbackDetail?: string) => void;
}

function createEmptyRootNode(groupId: number, rootName: string): OfflineRepoTreeNode {
    return {
        id: `group-${groupId}`,
        kind: 'ROOT',
        name: rootName,
        path: '',
        children: [],
        scheduleState: 'NONE',
        schedulePeriod: null,
        dependencyCount: 0,
        hasChildren: true,
    };
}

export function useOfflineRepoTree({
    groupId,
    activeFlowPath,
    savedDocument,
    showError,
}: UseOfflineRepoTreeParams) {
    const [repoTree, setRepoTree] = useState<OfflineRepoTreeResponse | null>(null);
    const [treeLoading, setTreeLoading] = useState(false);
    const [loadingDirs, setLoadingDirs] = useState<ReadonlySet<string>>(() => new Set());
    const treeRequestGeneration = useRef(0);
    const loadedDirsRef = useRef<Set<string>>(new Set());
    const inFlightDirsRef = useRef<Set<string>>(new Set());
    const activeFlowPathRef = useRef(activeFlowPath ?? null);
    activeFlowPathRef.current = activeFlowPath ?? null;

    useEffect(() => {
        const unsubscribe = useAuthStore.subscribe((state, previous) => {
            if (state.currentGroup?.id === previous.currentGroup?.id && state.token === previous.token) return;
            treeRequestGeneration.current += 1;
            loadedDirsRef.current.clear();
            inFlightDirsRef.current.clear();
            setRepoTree(null);
            setTreeLoading(false);
            setLoadingDirs(new Set());
        });
        return () => {
            unsubscribe();
            treeRequestGeneration.current += 1;
        };
    }, []);

    useEffect(() => {
        if (!savedDocument || savedDocument.groupId !== groupId) return;
        setRepoTree((current) => {
            if (!current || current.groupId !== groupId) return current;
            const root = updateRepoTreeFlowStatus(current.root, savedDocument);
            const recentFlowNodes = prependRecentFlowNode(current.recentFlowNodes, savedDocument, root);
            return root === current.root && recentFlowNodes === current.recentFlowNodes
                ? current
                : { ...current, root, recentFlowNodes };
        });
    }, [groupId, savedDocument]);

    const applyChildrenPayload = useCallback((
        targetGroupId: number,
        rootName: string,
        childrenByParent: Record<string, OfflineRepoTreeNode[]>,
        recentFlowNodes?: OfflineRepoTreeNode[],
        replaceRoot = false,
    ) => {
        Object.keys(childrenByParent).forEach((dirPath) => {
            loadedDirsRef.current.add(normalizeFolderApiPath(dirPath));
        });
        setRepoTree((current) => {
            const baseRoot = !replaceRoot && current && current.groupId === targetGroupId
                ? current.root
                : createEmptyRootNode(targetGroupId, rootName);
            const nextRoot = mergeRepoTreeChildren(baseRoot, childrenByParent);
            const nextRecent = recentFlowNodes ?? current?.recentFlowNodes;
            return {
                groupId: targetGroupId,
                root: nextRoot,
                recentFlowNodes: nextRecent,
            };
        });
    }, []);

    const refreshRepoTree = useCallback(async (options?: { silent?: boolean }) => {
        const snapshot = useAuthStore.getState();
        if (!groupId || snapshot.currentGroup?.id !== groupId) return;
        const generation = ++treeRequestGeneration.current;
        const isCurrent = () => {
            const state = useAuthStore.getState();
            return treeRequestGeneration.current === generation
                && state.currentGroup?.id === groupId && state.token === snapshot.token;
        };
        setTreeLoading(true);
        try {
            const revealPath = activeFlowPathRef.current ?? undefined;
            const lazyPayload = typeof getOfflineRepoTreeChildren === 'function'
                ? await getOfflineRepoTreeChildren(groupId, {
                    parentPath: '_flows',
                    revealPath,
                    includeRecent: true,
                })
                : undefined;
            if (!isCurrent()) return;
            if (lazyPayload) {
                loadedDirsRef.current.clear();
                inFlightDirsRef.current.clear();
                setLoadingDirs(new Set());
                applyChildrenPayload(
                    lazyPayload.groupId ?? groupId,
                    lazyPayload.rootName ?? snapshot.currentGroup?.name ?? '项目仓库',
                    lazyPayload.childrenByParent ?? { _flows: lazyPayload.children ?? [] },
                    lazyPayload.recentFlowNodes,
                    true,
                );
                return;
            }
            const nextTree = await getOfflineRepoTree(groupId);
            if (isCurrent()) {
                loadedDirsRef.current.clear();
                setRepoTree(nextTree);
            }
        } catch (error) {
            if (isCurrent() && !options?.silent) showError(error, '项目树读取失败', '');
        } finally {
            if (isCurrent()) setTreeLoading(false);
        }
    }, [applyChildrenPayload, groupId, showError]);

    const loadDirectoryChildren = useCallback(async (dirApiPath: string) => {
        const snapshot = useAuthStore.getState();
        if (!groupId || snapshot.currentGroup?.id !== groupId) return;
        if (typeof getOfflineRepoTreeChildren !== 'function') return;
        const normalizedDir = normalizeFolderApiPath(dirApiPath);
        if (loadedDirsRef.current.has(normalizedDir) || inFlightDirsRef.current.has(normalizedDir)) return;

        const generation = treeRequestGeneration.current;
        const isCurrent = () => {
            const state = useAuthStore.getState();
            return treeRequestGeneration.current === generation
                && state.currentGroup?.id === groupId && state.token === snapshot.token;
        };

        inFlightDirsRef.current.add(normalizedDir);
        setLoadingDirs(new Set(inFlightDirsRef.current));
        try {
            const payload = await getOfflineRepoTreeChildren(groupId, {
                parentPath: normalizedDir,
                includeRecent: false,
            });
            if (!isCurrent() || !payload) return;
            applyChildrenPayload(
                payload.groupId ?? groupId,
                payload.rootName ?? snapshot.currentGroup?.name ?? '项目仓库',
                payload.childrenByParent ?? { [normalizedDir]: payload.children ?? [] },
            );
        } catch (error) {
            if (isCurrent()) showError(error, '目录加载失败', '');
        } finally {
            inFlightDirsRef.current.delete(normalizedDir);
            if (isCurrent()) setLoadingDirs(new Set(inFlightDirsRef.current));
        }
    }, [applyChildrenPayload, groupId, showError]);

    const revealFlowPath = useCallback(async (flowApiPath: string) => {
        const snapshot = useAuthStore.getState();
        if (!groupId || snapshot.currentGroup?.id !== groupId) return;
        if (typeof getOfflineRepoTreeChildren !== 'function') return;
        const ancestors = getAncestorFolderApiPaths(flowApiPath);
        const allLoaded = ancestors.every((dir) => loadedDirsRef.current.has(dir));
        if (allLoaded) return;

        const generation = treeRequestGeneration.current;
        const isCurrent = () => {
            const state = useAuthStore.getState();
            return treeRequestGeneration.current === generation
                && state.currentGroup?.id === groupId && state.token === snapshot.token;
        };

        try {
            const payload = await getOfflineRepoTreeChildren(groupId, {
                parentPath: '_flows',
                revealPath: flowApiPath,
                includeRecent: false,
            });
            if (!isCurrent() || !payload) return;
            applyChildrenPayload(
                payload.groupId ?? groupId,
                payload.rootName ?? snapshot.currentGroup?.name ?? '项目仓库',
                payload.childrenByParent ?? {},
            );
        } catch (error) {
            if (isCurrent()) showError(error, '定位任务目录失败', '');
        }
    }, [applyChildrenPayload, groupId, showError]);

    const refreshDirectories = useCallback(async (
        dirApiPaths: readonly string[],
        options?: RefreshDirectoriesOptions,
    ) => {
        const snapshot = useAuthStore.getState();
        if (!groupId || snapshot.currentGroup?.id !== groupId) return;
        if (typeof getOfflineRepoTreeChildren !== 'function') {
            await refreshRepoTree();
            return;
        }
        const prefixes = (options?.removePrefixes ?? [])
            .map((p) => p.trim().replace(/^\/+|\/+$/g, ''))
            .filter(Boolean);
        if (prefixes.length > 0) {
            Array.from(loadedDirsRef.current).forEach((dir) => {
                if (prefixes.some((prefix) => dir === prefix || dir.startsWith(`${prefix}/`))) {
                    loadedDirsRef.current.delete(dir);
                }
            });
        }

        const requested = new Set<string>();
        dirApiPaths.forEach((raw) => {
            const normalized = normalizeFolderApiPath(raw);
            if (normalized === '_flows' || loadedDirsRef.current.has(normalized)) {
                requested.add(normalized);
            }
        });
        if (requested.size === 0 && !options?.revealPath) {
            requested.add('_flows');
        }
        const targets = requested.size > 0 ? Array.from(requested) : ['_flows'];
        const generation = treeRequestGeneration.current;
        const isCurrent = () => {
            const state = useAuthStore.getState();
            return treeRequestGeneration.current === generation
                && state.currentGroup?.id === groupId && state.token === snapshot.token;
        };

        try {
            const responses = await Promise.all(
                targets.map((dir, index) => getOfflineRepoTreeChildren(groupId, {
                    parentPath: dir,
                    revealPath: index === 0 ? options?.revealPath : undefined,
                    includeRecent: index === 0 ? (options?.includeRecent ?? true) : false,
                })),
            );
            if (!isCurrent()) return;
            if (responses.some((res) => !res)) {
                await refreshRepoTree({ silent: options?.silent });
                return;
            }
            const mergedByParent: Record<string, OfflineRepoTreeNode[]> = {};
            let rootName = snapshot.currentGroup?.name ?? '项目仓库';
            let recentFlowNodes: OfflineRepoTreeNode[] | undefined;
            responses.forEach((res, index) => {
                if (!res) return;
                if (res.rootName) rootName = res.rootName;
                if (index === 0 && (options?.includeRecent ?? true) && res.recentFlowNodes) {
                    recentFlowNodes = res.recentFlowNodes;
                }
                Object.assign(
                    mergedByParent,
                    res.childrenByParent ?? { [normalizeFolderApiPath(res.parentPath)]: res.children ?? [] },
                );
            });
            applyChildrenPayload(groupId, rootName, mergedByParent, recentFlowNodes);
        } catch (error) {
            if (isCurrent() && !options?.silent) showError(error, '刷新目录失败', '');
        }
    }, [applyChildrenPayload, groupId, refreshRepoTree, showError]);

    const repoTreeNodeIndex = useMemo(
        () => (repoTree ? indexNodesByTreePath(repoTree.root, repoTree.recentFlowNodes) : null),
        [repoTree],
    );

    const resolveTreeNode = useCallback(
        (treePath: string) => repoTreeNodeIndex?.get(treePath) ?? null,
        [repoTreeNodeIndex],
    );

    return {
        repoTree,
        treeLoading,
        loadingDirs,
        refreshRepoTree,
        refreshDirectories,
        loadDirectoryChildren,
        revealFlowPath,
        resolveTreeNode,
    };
}

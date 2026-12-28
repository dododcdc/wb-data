import { useEffect, useMemo, useRef, useState } from 'react';
import {
    ArrowLeftRight,
    ArrowUpRight,
    Check,
    ChevronDown,
    ChevronRight,
    FileCode2,
    FolderOpen,
    FolderPlus,
    GitBranch,
    GitCommitHorizontal,
    GitMerge,
    LoaderCircle,
    LocateFixed,
    Lock,
    Plus,
    RefreshCcw,
    Search,
    X,
} from 'lucide-react';

import type { AssetOwnerSummary, OwnerStatus } from '../../api/groupSettings';
import {
    searchOfflineRepoTree,
    type BranchItem,
    type OfflineRepoTreeNode,
    type OfflineRepoTreeResponse,
    type OfflineRepoTreeSearchResponse,
} from '../../api/offline';
import { SimpleSelect } from '../../components/SimpleSelect';
import { formatOwnerDisplay } from '../../components/owner/ownerUtils';
import { Tooltip, TooltipContent, TooltipTrigger } from '../../components/ui/tooltip';
import { OfflineRepoTree, type OfflineRepoTreeHandle } from './repo/OfflineRepoTree';
import { SCHEDULE_BADGE_SPRITE, renderScheduleBadge } from './repo/offlineTreeBadges';
import { flowApiPathToTreePath, indexNodesByTreePath } from './repo/repoTreePaths';
import type { BranchDirtyState } from './repo/useOfflineRepositoryWorkflow';

interface BranchControls {
    label: string;
    canSwitch: boolean;
    canCreate?: boolean;
    canSyncMain?: boolean;
    isProtectedMainBranch?: boolean;
    menuOpen: boolean;
    tooltipOpen: boolean;
    loading: boolean;
    switching: boolean;
    syncing?: boolean;
    branches: BranchItem[];
    dirtyState: BranchDirtyState | null;
    onToggleMenu: () => void;
    onMenuOpenChange: (open: boolean) => void;
    onTooltipOpenChange: (open: boolean) => void;
    onSwitch: (branchName: string) => void;
    onOpenCreate?: () => void;
    onSyncMain?: () => void;
}

interface RepositoryControls {
    available: boolean;
    loading: boolean;
    committing: boolean;
    pushLoading: boolean;
    canRefresh?: boolean;
    canCommit: boolean;
    canPush: boolean;
    dirty: boolean;
    ahead: boolean;
    onRefresh: () => void;
    onOpenCommit: () => void;
    onOpenPush: () => void;
}

interface CreationControls {
    canWrite: boolean;
    menuOpen: boolean;
    onMenuOpenChange: (open: boolean) => void;
    onOpenNewFlow: () => void;
    onOpenNewFolder: () => void;
}

interface TreeControls {
    groupId?: number | null;
    data: OfflineRepoTreeResponse | null;
    loading: boolean;
    loadingDirs?: ReadonlySet<string>;
    flowLoading: boolean;
    activeFlowPath: string | null;
    canWrite: boolean;
    currentUserId?: number | null;
    ownerSummaries?: AssetOwnerSummary[];
    canBulkTransferOwner?: boolean;
    onOpenBulkTransferOwner?: (initialFromOwnerUserId: number | null) => void;
    onOpenFlow: (path: string) => void;
    onExpandDirectory?: (dirApiPath: string) => void;
    onRevealFlow?: (flowApiPath: string) => Promise<void>;
    onContextMenu: (node: OfflineRepoTreeNode, position: { x: number; y: number }) => void;
    onMoveNode: (sourceTreePath: string, newTreePath: string) => Promise<void>;
}

const OWNER_FILTER_ALL = 'ALL';
const OWNER_FILTER_MINE = 'MINE';
const OWNER_FILTER_UNASSIGNED = 'UNASSIGNED';

function parseSelectedOwnerUserId(filter: string, currentUserId: number | null | undefined): number | null {
    if (filter === OWNER_FILTER_MINE) return currentUserId ?? null;
    if (filter.startsWith('USER:')) {
        const parsed = Number(filter.slice(5));
        return Number.isFinite(parsed) ? parsed : null;
    }
    return null;
}

function mapOwnerFilterToApiParam(
    filter: string,
    currentUserId: number | null | undefined,
): string | undefined {
    if (filter === OWNER_FILTER_ALL) return undefined;
    if (filter === OWNER_FILTER_UNASSIGNED) return 'UNASSIGNED';
    if (filter === OWNER_FILTER_MINE) {
        return currentUserId != null ? String(currentUserId) : 'UNASSIGNED';
    }
    if (filter.startsWith('USER:')) {
        return filter.slice(5);
    }
    return undefined;
}

function matchesOwnerFilter(
    node: OfflineRepoTreeNode,
    filter: string,
    currentUserId: number | null | undefined,
): boolean {
    if (filter === OWNER_FILTER_ALL) return true;
    if (filter === OWNER_FILTER_MINE) {
        return currentUserId != null && node.ownerUserId === currentUserId;
    }
    if (filter === OWNER_FILTER_UNASSIGNED) {
        return node.ownerUserId == null;
    }
    if (filter.startsWith('USER:')) {
        const targetId = Number(filter.slice(5));
        return node.ownerUserId === targetId;
    }
    return true;
}

function filterTreeByOwner(
    node: OfflineRepoTreeNode,
    filter: string,
    currentUserId: number | null | undefined,
    isRoot = true,
): OfflineRepoTreeNode | null {
    if (filter === OWNER_FILTER_ALL) return node;
    if (node.kind === 'FLOW') {
        return matchesOwnerFilter(node, filter, currentUserId) ? node : null;
    }
    const nextChildren = (node.children ?? [])
        .map((child) => filterTreeByOwner(child, filter, currentUserId, false))
        .filter((child): child is OfflineRepoTreeNode => child !== null);
    if (!isRoot && nextChildren.length === 0) {
        return null;
    }
    return {
        ...node,
        children: nextChildren,
    };
}

function collectFlowOwners(
    node: OfflineRepoTreeNode | null | undefined,
    summaries: AssetOwnerSummary[] = [],
): { owners: AssetOwnerSummary[]; hasUnassigned: boolean; totalFlows: number } {
    const byId = new Map<number, AssetOwnerSummary>();
    let hasUnassigned = false;
    let totalFlows = 0;

    for (const item of summaries) {
        if (item.userId != null) {
            byId.set(item.userId, { ...item });
        }
    }

    const walk = (curr: OfflineRepoTreeNode) => {
        if (curr.kind === 'FLOW') {
            totalFlows += 1;
            if (curr.ownerUserId == null) {
                hasUnassigned = true;
            } else if (!byId.has(curr.ownerUserId)) {
                byId.set(curr.ownerUserId, {
                    userId: curr.ownerUserId,
                    displayName: curr.ownerName ?? null,
                    username: curr.ownerUsername ?? null,
                    status: (curr.ownerStatus as OwnerStatus | null | undefined) ?? 'ACTIVE',
                    count: 1,
                });
            }
            return;
        }
        curr.children?.forEach(walk);
    };
    if (node) walk(node);

    const owners = Array.from(byId.values()).sort((a, b) => {
        const nameA = a.displayName || a.username || '';
        const nameB = b.displayName || b.username || '';
        return nameA.localeCompare(nameB, 'zh-CN');
    });
    return { owners, hasUnassigned, totalFlows };
}

interface OfflineWorkbenchSidebarProps {
    isGroupAdmin?: boolean;
    branch: BranchControls;
    repository: RepositoryControls;
    creation: CreationControls;
    tree: TreeControls;
}

function GitPushIcon({ dirty }: { dirty: boolean }) {
    return (
        <span style={{ position: 'relative', display: 'inline-flex' }}>
            <ArrowUpRight size={16} />
            {dirty && <span className="offline-toolbar-dot" />}
        </span>
    );
}

export function OfflineWorkbenchSidebar({
    isGroupAdmin = false,
    branch,
    repository,
    creation,
    tree,
}: OfflineWorkbenchSidebarProps) {
    const branchSwitcherRef = useRef<HTMLDivElement>(null);
    const treeHandleRef = useRef<OfflineRepoTreeHandle>(null);
    const isSearchComposingRef = useRef(false);
    const [treeVisible, setTreeVisible] = useState(true);
    const [treeSearch, setTreeSearch] = useState('');
    const branchMenuOpen = branch.menuOpen;
    const setBranchMenuOpen = branch.onMenuOpenChange;
    const currentBranch = useMemo(
        () => branch.branches.find((item) => item.current)
            ?? branch.branches.find((item) => item.name === branch.label)
            ?? null,
        [branch.branches, branch.label],
    );
    const switchableBranches = useMemo(
        () => branch.branches.filter((item) => !item.current && item.name !== branch.label),
        [branch.branches, branch.label],
    );
    const [ownerFilter, setOwnerFilter] = useState<string>(OWNER_FILTER_ALL);
    const [debouncedSearch, setDebouncedSearch] = useState('');
    const [serverSearchResult, setServerSearchResult] = useState<OfflineRepoTreeSearchResponse | null>(null);
    const [serverSearchLoading, setServerSearchLoading] = useState(false);
    const serverSearchGenRef = useRef(0);
    const effectiveGroupId = tree.groupId ?? tree.data?.groupId ?? null;
    const serverSearchCapable = Boolean(tree.groupId != null && typeof searchOfflineRepoTree === 'function');

    const ownerCollection = useMemo(
        () => collectFlowOwners(tree.data?.root, tree.ownerSummaries),
        [tree.data?.root, tree.ownerSummaries],
    );
    const ownerFilterOptions = useMemo(() => {
        const opts: Array<{ value: string; label: string }> = [
            { value: OWNER_FILTER_ALL, label: '全部负责人' },
        ];
        if (tree.currentUserId != null) {
            opts.push({ value: OWNER_FILTER_MINE, label: '我负责的' });
        }
        for (const item of ownerCollection.owners) {
            if (item.userId == null) continue;
            const display = formatOwnerDisplay(item.displayName, item.username);
            opts.push({
                value: `USER:${item.userId}`,
                label: item.count > 0 ? `${display} (${item.count})` : display,
            });
        }
        if (ownerCollection.hasUnassigned) {
            opts.push({ value: OWNER_FILTER_UNASSIGNED, label: '未指定负责人' });
        }
        return opts;
    }, [ownerCollection.hasUnassigned, ownerCollection.owners, tree.currentUserId]);

    const filteredRoot = useMemo(() => {
        if (!tree.data) return null;
        return filterTreeByOwner(tree.data.root, ownerFilter, tree.currentUserId) ?? {
            ...tree.data.root,
            children: [],
        };
    }, [ownerFilter, tree.currentUserId, tree.data]);

    const filteredRecentFlowNodes = useMemo(() => {
        const recent = tree.data?.recentFlowNodes ?? [];
        if (ownerFilter === OWNER_FILTER_ALL) return recent;
        return recent.filter((node) => matchesOwnerFilter(node, ownerFilter, tree.currentUserId));
    }, [ownerFilter, tree.currentUserId, tree.data]);

    const trimmedSearch = treeSearch.trim();
    const serverQueryActive = serverSearchCapable && (debouncedSearch.length > 0 || ownerFilter !== OWNER_FILTER_ALL);
    const activeServerTree = serverQueryActive && serverSearchResult ? serverSearchResult : null;

    const treeNodeIndex = useMemo(() => {
        if (activeServerTree) {
            return indexNodesByTreePath(activeServerTree.root, []);
        }
        return tree.data ? indexNodesByTreePath(tree.data.root, filteredRecentFlowNodes) : null;
    }, [activeServerTree, filteredRecentFlowNodes, tree.data]);

    useEffect(() => {
        setTreeVisible(true);
    }, [tree.data?.groupId]);

    useEffect(() => {
        isSearchComposingRef.current = false;
        serverSearchGenRef.current += 1;
        setTreeSearch('');
        setDebouncedSearch('');
        setOwnerFilter(OWNER_FILTER_ALL);
        setServerSearchResult(null);
        setServerSearchLoading(false);
        treeHandleRef.current?.setSearch(null);
    }, [tree.data?.groupId, branch.label]);

    useEffect(() => {
        if (!serverSearchCapable) {
            setDebouncedSearch('');
            return undefined;
        }
        if (isSearchComposingRef.current) {
            return undefined;
        }
        if (!trimmedSearch) {
            setDebouncedSearch('');
            return undefined;
        }
        const timer = window.setTimeout(() => {
            setDebouncedSearch(trimmedSearch);
        }, 250);
        return () => window.clearTimeout(timer);
    }, [serverSearchCapable, trimmedSearch]);

    useEffect(() => {
        if (!serverQueryActive || effectiveGroupId == null) {
            serverSearchGenRef.current += 1;
            setServerSearchResult(null);
            setServerSearchLoading(false);
            return;
        }
        const generation = ++serverSearchGenRef.current;
        const apiOwner = mapOwnerFilterToApiParam(ownerFilter, tree.currentUserId);
        setServerSearchLoading(true);
        void searchOfflineRepoTree(effectiveGroupId, {
            keyword: debouncedSearch || undefined,
            ownerFilter: apiOwner,
            limit: 200,
        }).then((result) => {
            if (serverSearchGenRef.current !== generation) return;
            if (result && result.root) {
                setServerSearchResult(result);
            } else {
                setServerSearchResult(null);
            }
        }).catch(() => {
            if (serverSearchGenRef.current === generation) {
                setServerSearchResult(null);
            }
        }).finally(() => {
            if (serverSearchGenRef.current === generation) {
                setServerSearchLoading(false);
            }
        });
    }, [branch.label, debouncedSearch, effectiveGroupId, ownerFilter, serverQueryActive, tree.currentUserId, tree.data]);

    const applyTreeSearch = (nextValue: string) => {
        const trimmed = nextValue.trim();
        if (trimmed && !treeVisible) {
            setTreeVisible(true);
        }
        if (!serverSearchCapable) {
            treeHandleRef.current?.setSearch(trimmed || null);
            return;
        }
        if (!trimmed) {
            setDebouncedSearch('');
            treeHandleRef.current?.setSearch(null);
        }
    };

    useEffect(() => {
        if (!branchMenuOpen) return;

        const handleMouseDown = (event: globalThis.MouseEvent) => {
            const target = event.target;
            if (target instanceof Node && branchSwitcherRef.current?.contains(target)) {
                return;
            }
            setBranchMenuOpen(false);
        };
        const handleKeyDown = (event: KeyboardEvent) => {
            if (event.key === 'Escape') {
                event.preventDefault();
                setBranchMenuOpen(false);
            }
        };

        document.addEventListener('mousedown', handleMouseDown);
        document.addEventListener('keydown', handleKeyDown);
        return () => {
            document.removeEventListener('mousedown', handleMouseDown);
            document.removeEventListener('keydown', handleKeyDown);
        };
    }, [branchMenuOpen, setBranchMenuOpen]);

    const busy = repository.loading || tree.loading || tree.flowLoading;
    const canLocateActiveFlow = Boolean(
        repository.available
        && !busy
        && !branch.switching
        && tree.activeFlowPath
        && (tree.onRevealFlow || treeNodeIndex?.has(flowApiPathToTreePath(tree.activeFlowPath))),
    );
    const handleRootToggle = () => {
        if (treeVisible) {
            setTreeVisible(false);
            return;
        }
        setTreeVisible(true);
    };
    const handleLocateActiveFlow = () => {
        if (!tree.activeFlowPath) return;
        const activePath = tree.activeFlowPath;
        if (ownerFilter !== OWNER_FILTER_ALL || treeSearch) {
            setTreeSearch('');
            setDebouncedSearch('');
            setOwnerFilter(OWNER_FILTER_ALL);
            setServerSearchResult(null);
            treeHandleRef.current?.setSearch(null);
        }
        const reveal = () => {
            if (!treeVisible) {
                setTreeVisible(true);
                requestAnimationFrame(() => treeHandleRef.current?.revealFlow(activePath));
                return;
            }
            if (tree.onRevealFlow) {
                requestAnimationFrame(() => treeHandleRef.current?.revealFlow(activePath));
                return;
            }
            treeHandleRef.current?.revealFlow(activePath);
        };
        if (tree.onRevealFlow) {
            void tree.onRevealFlow(activePath).then(reveal);
            return;
        }
        reveal();
    };

    return (
        <aside className="offline-rail h-full">
            <div className="offline-rail-toolbar">
                <div className="offline-branch-switcher" ref={branchSwitcherRef}>
                    {branch.canSwitch ? (
                        <Tooltip open={branch.menuOpen ? false : branch.tooltipOpen} onOpenChange={branch.onTooltipOpenChange}>
                            <TooltipTrigger asChild>
                                <button
                                    type="button"
                                    className="offline-branch-selector offline-branch-selector-button"
                                    aria-label={`切换分支，当前 ${branch.label}`}
                                    aria-expanded={branch.menuOpen}
                                    onClick={branch.onToggleMenu}
                                    disabled={repository.loading || tree.loading || branch.switching}
                                >
                                    {branch.switching ? (
                                        <LoaderCircle size={13} className="offline-branch-selector-icon offline-spin" aria-hidden="true" />
                                    ) : (
                                        <GitBranch size={13} className="offline-branch-selector-icon" aria-hidden="true" />
                                    )}
                                    <span className="offline-branch-selector-value">{branch.label}</span>
                                    <ChevronDown size={12} className={`offline-branch-badge-caret ${branch.menuOpen ? 'is-open' : ''}`} aria-hidden="true" />
                                </button>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">当前分支：{branch.label}</TooltipContent>
                        </Tooltip>
                    ) : (
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <span className="offline-branch-selector offline-branch-selector-readonly">
                                    <GitBranch size={13} className="offline-branch-selector-icon" aria-hidden="true" />
                                    <span className="offline-branch-selector-value">{branch.label}</span>
                                </span>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">
                                当前分支：{branch.label}（仓库未初始化，暂不可切换分支）
                            </TooltipContent>
                        </Tooltip>
                    )}

                    {branch.canSwitch ? (
                        <div className={`offline-branch-menu ${branch.menuOpen ? 'open' : ''}`} role="dialog" aria-label="切换分支" aria-hidden={!branch.menuOpen}>
                            <div className="offline-branch-menu-inner">
                                <div className="offline-branch-menu-surface">

                                    {branch.loading ? (
                                        <div className="offline-branch-menu-empty" role="status">
                                            <LoaderCircle size={14} className="offline-spin" aria-hidden="true" />
                                            <span className="sr-only">正在加载分支</span>
                                        </div>
                                    ) : (
                                        <>
                                            <div className="offline-branch-list" aria-label="可切换分支">
                                                {currentBranch ? (
                                                    <div className="offline-branch-row is-current" title={currentBranch.name}>
                                                        <GitBranch size={13} className="offline-branch-row-icon" aria-hidden="true" />
                                                        <span className="offline-branch-row-name">{currentBranch.name}</span>
                                                        <Check size={13} className="offline-branch-row-check" aria-hidden="true" />
                                                    </div>
                                                ) : null}
                                                {switchableBranches.map((item) => (
                                                    <button
                                                        key={item.name}
                                                        type="button"
                                                        className="offline-branch-row"
                                                        aria-label={`切换到 ${item.name}`}
                                                        title={item.name}
                                                        onClick={() => branch.onSwitch(item.name)}
                                                        disabled={branch.switching || branch.syncing}
                                                    >
                                                        <GitBranch size={13} className="offline-branch-row-icon" aria-hidden="true" />
                                                        <span className="offline-branch-row-name">{item.name}</span>
                                                    </button>
                                                ))}
                                                {switchableBranches.length === 0 ? (
                                                    <div className="offline-branch-menu-empty" role="note" aria-label="暂无其他可切换分支">
                                                        暂无其他可切换分支
                                                    </div>
                                                ) : null}
                                            </div>
                                            {branch.canSyncMain || branch.canCreate ? (
                                                <div className="offline-branch-menu-actions">
                                                    {branch.canSyncMain ? (
                                                        <button
                                                            type="button"
                                                            className="offline-branch-menu-action"
                                                            onClick={branch.onSyncMain}
                                                            disabled={branch.switching || branch.syncing}
                                                        >
                                                            {branch.syncing ? (
                                                                <LoaderCircle size={13} className="offline-spin" aria-hidden="true" />
                                                            ) : (
                                                                <GitMerge size={13} aria-hidden="true" />
                                                            )}
                                                            <span>{branch.syncing ? '正在同步 main…' : '从 main 同步最新改动'}</span>
                                                        </button>
                                                    ) : null}
                                                    {branch.canCreate ? (
                                                        <button
                                                            type="button"
                                                            className="offline-branch-menu-action"
                                                            onClick={branch.onOpenCreate}
                                                            disabled={branch.switching || branch.syncing}
                                                        >
                                                            <Plus size={13} aria-hidden="true" />
                                                            <span>新建分支</span>
                                                        </button>
                                                    ) : null}
                                                </div>
                                            ) : null}
                                        </>
                                    )}
                                </div>
                            </div>
                        </div>
                    ) : null}
                </div>
            </div>

            <div className="offline-rail-actions-bar">
                <div className="offline-rail-toolbar-actions">
                    {creation.canWrite ? (
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <div className="offline-rail-toolbar-btn-wrapper">
                                    <button
                                        type="button"
                                        className="offline-rail-toolbar-btn"
                                        aria-label="新建"
                                        onClick={() => creation.onMenuOpenChange(!creation.menuOpen)}
                                        disabled={!repository.available || busy}
                                    >
                                        <Plus size={14} />
                                    </button>
                                    {creation.menuOpen ? (
                                        <div className="offline-new-item-menu animate-in fade-in zoom-in-95" onMouseLeave={() => creation.onMenuOpenChange(false)}>
                                            <button type="button" className="offline-new-item-menu-item" onClick={creation.onOpenNewFlow}>
                                                <FileCode2 size={13} />新建任务
                                            </button>
                                            <button type="button" className="offline-new-item-menu-item" onClick={creation.onOpenNewFolder}>
                                                <FolderPlus size={13} />新建文件夹
                                            </button>
                                        </div>
                                    ) : null}
                                </div>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">新建</TooltipContent>
                        </Tooltip>
                    ) : null}

                    <Tooltip>
                        <TooltipTrigger asChild>
                            <button
                                type="button"
                                className="offline-rail-toolbar-btn"
                                aria-label="定位当前任务"
                                onClick={handleLocateActiveFlow}
                                disabled={!canLocateActiveFlow}
                            >
                                <LocateFixed size={14} />
                            </button>
                        </TooltipTrigger>
                        <TooltipContent className="tooltip-content" side="bottom">定位当前任务</TooltipContent>
                    </Tooltip>

                    {creation.canWrite || repository.canRefresh ? (
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <button
                                    type="button"
                                    className="offline-rail-toolbar-btn"
                                    aria-label="刷新"
                                    onClick={repository.onRefresh}
                                    disabled={!repository.available || busy}
                                >
                                    {repository.loading || tree.loading ? <LoaderCircle size={14} className="offline-spin" /> : <RefreshCcw size={14} />}
                                </button>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">刷新</TooltipContent>
                        </Tooltip>
                    ) : null}

                    {creation.canWrite ? (
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <span style={{ display: 'inline-flex' }}>
                                    <button
                                        type="button"
                                        className="offline-rail-toolbar-btn"
                                        aria-label="提交仓库改动"
                                        onClick={repository.onOpenCommit}
                                        disabled={!isGroupAdmin || !repository.canCommit || repository.committing || repository.loading || tree.loading}
                                    >
                                        <span className="relative flex">
                                            <GitCommitHorizontal size={14} />
                                            {isGroupAdmin && repository.dirty && <span className="offline-toolbar-dot" />}
                                        </span>
                                    </button>
                                </span>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">
                                {isGroupAdmin ? '提交仓库改动' : '需要项目组管理权限（group.settings）才能提交仓库改动'}
                            </TooltipContent>
                        </Tooltip>
                    ) : null}

                    {creation.canWrite ? (
                        <Tooltip>
                            <TooltipTrigger asChild>
                                <span style={{ display: 'inline-flex' }}>
                                    <button
                                        type="button"
                                        className="offline-rail-toolbar-btn"
                                        aria-label="推送"
                                        onClick={repository.onOpenPush}
                                        disabled={!isGroupAdmin || !repository.canPush || repository.pushLoading || repository.loading || tree.loading}
                                    >
                                        {repository.pushLoading && isGroupAdmin ? <LoaderCircle size={14} className="offline-spin" /> : <GitPushIcon dirty={isGroupAdmin && repository.ahead} />}
                                    </button>
                                </span>
                            </TooltipTrigger>
                            <TooltipContent className="tooltip-content" side="bottom">
                                {isGroupAdmin ? '推送' : '需要项目组管理权限（group.settings）才能推送仓库'}
                            </TooltipContent>
                        </Tooltip>
                    ) : null}
                </div>
            </div>

            {branch.isProtectedMainBranch ? (
                <div className="offline-main-readonly-banner" role="note">
                    <span className="offline-main-readonly-text">
                        <Lock size={12} aria-hidden="true" />
                        <span>main 分支仅只读查看</span>
                    </span>
                    {branch.canCreate ? (
                        <button
                            type="button"
                            className="offline-main-readonly-action"
                            onClick={branch.onOpenCreate}
                        >
                            新建分支
                        </button>
                    ) : null}
                </div>
            ) : null}

            <section className="offline-rail-panel offline-rail-panel-grow">
                {tree.loading && !tree.data ? (
                    <div className="offline-rail-empty" role="status">
                        <span className="sr-only">正在加载项目树</span>
                        <div className="offline-rail-tree-skeleton" aria-hidden="true">
                            <span className="skeleton-line offline-rail-tree-skeleton-row" />
                            <span className="skeleton-line offline-rail-tree-skeleton-row is-indented" />
                            <span className="skeleton-line offline-rail-tree-skeleton-row is-indented" />
                            <span className="skeleton-line offline-rail-tree-skeleton-row" />
                        </div>
                    </div>
                ) : !tree.data?.root ? (
                    <div className="offline-rail-empty">
                        当前仓库还没有可打开的任务。
                    </div>
                ) : (
                    <div className="offline-tree-shell">
                        <div className="offline-tree-search">
                            <Search size={13} className="offline-tree-search-icon" aria-hidden="true" />
                            <input
                                type="search"
                                className="offline-tree-search-input"
                                aria-label="筛选任务"
                                placeholder="筛选任务..."
                                value={treeSearch}
                                onCompositionStart={() => {
                                    isSearchComposingRef.current = true;
                                }}
                                onCompositionEnd={(event) => {
                                    isSearchComposingRef.current = false;
                                    const next = event.currentTarget.value;
                                    setTreeSearch(next);
                                    applyTreeSearch(next);
                                }}
                                onChange={(event) => {
                                    const next = event.target.value;
                                    setTreeSearch(next);
                                    if (!isSearchComposingRef.current) {
                                        applyTreeSearch(next);
                                    }
                                }}
                                onKeyDown={(event) => {
                                    if (event.key === 'Escape' && treeSearch) {
                                        event.preventDefault();
                                        event.stopPropagation();
                                        setTreeSearch('');
                                        applyTreeSearch('');
                                    }
                                }}
                            />
                            {treeSearch ? (
                                <button
                                    type="button"
                                    className="offline-tree-search-clear"
                                    aria-label="清空任务筛选"
                                    onClick={() => {
                                        setTreeSearch('');
                                        applyTreeSearch('');
                                    }}
                                >
                                    <X size={12} aria-hidden="true" />
                                </button>
                            ) : null}
                        </div>
                        <div className="offline-tree-owner-row">
                            <SimpleSelect
                                id="offline-tree-owner-filter"
                                size="sm"
                                className="offline-tree-owner-select"
                                value={ownerFilter}
                                options={ownerFilterOptions}
                                onChange={(nextValue) => {
                                    setOwnerFilter(nextValue);
                                    if (nextValue !== OWNER_FILTER_ALL && !treeVisible) {
                                        setTreeVisible(true);
                                    }
                                }}
                                ariaLabel="按负责人筛选任务"
                                placeholder="全部负责人"
                            />
                            {tree.canBulkTransferOwner && tree.onOpenBulkTransferOwner ? (
                                <Tooltip>
                                    <TooltipTrigger asChild>
                                        <button
                                            type="button"
                                            className="offline-tree-owner-transfer-btn"
                                            aria-label="按负责人批量转移"
                                            disabled={ownerCollection.owners.length === 0}
                                            onClick={() => {
                                                tree.onOpenBulkTransferOwner?.(
                                                    parseSelectedOwnerUserId(ownerFilter, tree.currentUserId),
                                                );
                                            }}
                                        >
                                            <ArrowLeftRight size={13} aria-hidden="true" />
                                        </button>
                                    </TooltipTrigger>
                                    <TooltipContent className="tooltip-content" side="bottom">
                                        按负责人批量转移任务
                                    </TooltipContent>
                                </Tooltip>
                            ) : null}
                        </div>
                        <button
                            type="button"
                            className={`offline-tree-root-label${treeVisible ? '' : ' is-collapsed'}`}
                            title={tree.data.root.name}
                            onClick={handleRootToggle}
                            onContextMenu={(event) => {
                                event.preventDefault();
                                if (creation.canWrite) tree.onContextMenu(tree.data!.root, { x: event.clientX, y: event.clientY });
                            }}
                        >
                            <span className={`offline-tree-row-caret${treeVisible ? ' is-expanded' : ''}`}>
                                <ChevronRight size={14} />
                            </span>
                            <span className="offline-tree-row-icon"><FolderOpen size={15} /></span>
                            <span className="offline-tree-row-label">{tree.data.root.name}</span>
                        </button>
                        <div hidden={!treeVisible} style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
                            {activeServerTree?.truncated ? (
                                <div className="offline-tree-search-truncated" role="status">
                                    仅显示前 {activeServerTree.matchCount} 条结果，请输入更精确的关键词
                                </div>
                            ) : null}
                            {activeServerTree ? (
                                (activeServerTree.root.children?.length ?? 0) === 0 ? (
                                    <div className="offline-tree-owner-empty" role="status">
                                        {debouncedSearch ? '没有匹配的任务' : '当前负责人筛选下暂无任务'}
                                    </div>
                                ) : (
                                    <OfflineRepoTree
                                        key={`${tree.data.groupId}:${branch.label}:search`}
                                        ref={treeHandleRef}
                                        className="offline-repo-tree"
                                        root={activeServerTree.root}
                                        recentFlowNodes={[]}
                                        dataKey={`${tree.data.groupId}:${branch.label}:search`}
                                        serverSearchActive
                                        selectedTreePath={tree.activeFlowPath ? flowApiPathToTreePath(tree.activeFlowPath) : null}
                                        canWrite={tree.canWrite && !busy && !branch.switching}
                                        iconSpriteSheet={SCHEDULE_BADGE_SPRITE}
                                        noSearchMatchesText="没有匹配的任务"
                                        renderBadge={renderScheduleBadge}
                                        onOpenFlow={tree.onOpenFlow}
                                        onMoveNode={tree.onMoveNode}
                                        onContextMenu={(treePath, position) => {
                                            const node = treeNodeIndex?.get(treePath);
                                            if (node && (node.kind === 'FLOW' || creation.canWrite)) {
                                                tree.onContextMenu(node, position);
                                            }
                                        }}
                                    />
                                )
                            ) : serverQueryActive && serverSearchLoading ? (
                                <div className="offline-tree-owner-empty" role="status">正在搜索任务…</div>
                            ) : ownerFilter !== OWNER_FILTER_ALL && (filteredRoot?.children?.length ?? 0) === 0 ? (
                                <div className="offline-tree-owner-empty">当前负责人筛选下暂无任务</div>
                            ) : (
                                <OfflineRepoTree
                                    key={`${tree.data.groupId}:${branch.label}:${ownerFilter}`}
                                    ref={treeHandleRef}
                                    className="offline-repo-tree"
                                    root={filteredRoot ?? tree.data.root}
                                    recentFlowNodes={filteredRecentFlowNodes}
                                    dataKey={`${tree.data.groupId}:${branch.label}:${ownerFilter}`}
                                    loadingDirs={tree.loadingDirs}
                                    selectedTreePath={tree.activeFlowPath ? flowApiPathToTreePath(tree.activeFlowPath) : null}
                                    canWrite={tree.canWrite && !busy && !branch.switching}
                                    iconSpriteSheet={SCHEDULE_BADGE_SPRITE}
                                    noSearchMatchesText="没有匹配的任务"
                                    renderBadge={renderScheduleBadge}
                                    onExpandDirectory={tree.onExpandDirectory}
                                    onOpenFlow={tree.onOpenFlow}
                                    onMoveNode={tree.onMoveNode}
                                    onContextMenu={(treePath, position) => {
                                        const node = treeNodeIndex?.get(treePath);
                                        if (node && (node.kind === 'FLOW' || creation.canWrite)) {
                                            tree.onContextMenu(node, position);
                                        }
                                    }}
                                />
                            )}
                        </div>
                    </div>
                )}
            </section>
        </aside>
    );
}

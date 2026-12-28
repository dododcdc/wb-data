import { useCallback, useEffect, useRef, useState, type SetStateAction } from 'react';
import {
    createOfflineFolder,
    deleteOfflineFlow,
    deleteOfflineFolder,
    moveOfflineFlow,
    moveOfflineFolder,
    saveOfflineFlowDocument,
    type OfflineCrossGroupDependency,
    type OfflineRepoTreeNode,
} from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../../utils/error';
import { getActiveOfflineBranchForRequest } from '../../../utils/offlineBranchStore';
import { clearDeletedFolderDraftState } from '../draft/deletedFolderDraftState';
import {
    buildRecoverySnapshotFromSession,
    hasFlowDraftChanges,
    relocateFlowDocument,
    type FlowDraftSession,
} from '../draft/flowDraftController';
import {
    moveFolderRecoverySnapshots,
    moveRecoverySnapshot,
    readRecoverySnapshot,
    removeFolderRecoverySnapshots,
    removeRecoverySnapshot,
    writeRecoverySnapshot,
} from '../draft/recoverySnapshotStore';
import type { DraftRenameGuardSnapshot, OpenFlowDocumentOptions } from '../draft/useFlowEditingSession';
import { buildNewFlowDocumentPath, toFlowRelativeParent, validateFlowName } from './flowNameValidation';
import { getParentFolderApiPath, treePathToFlowApiPath, treePathToFolderApiPath } from './repoTreePaths';
import type { RefreshDirectoriesOptions } from './useOfflineRepoTree';

interface UseOfflineTreeMutationsParams {
    groupId: number | null;
    currentUserId?: number | null;
    activeFlowPath: string | null;
    draftSession: FlowDraftSession | null;
    defaultTimezone?: string;
    refreshRepoTree: () => Promise<void>;
    refreshDirectories?: (dirApiPaths: readonly string[], options?: RefreshDirectoriesOptions) => Promise<void>;
    onTreeStructureChanged?: () => void;
    openFlowDocument: (path: string, options?: OpenFlowDocumentOptions) => Promise<boolean>;
    leaveCurrentFlow: (session: FlowDraftSession) => void;
    setActiveFlowPath: (path: string | null) => void;
    setDraftSession: (value: SetStateAction<FlowDraftSession | null>) => void;
    showFeedback: (payload: FeedbackPayload, durationMs?: number) => void;
    resolveTreeNode: (treePath: string) => OfflineRepoTreeNode | null;
    flushPendingDraftIfDirty?: () => Promise<boolean>;
    onFlowPathRenamed?: (oldPath: string, newPath: string) => void;
    getDraftRenameSnapshot?: () => DraftRenameGuardSnapshot;
    setDraftPersistencePaused?: (paused: boolean) => void;
    hasUnresolvedSaveConflict?: boolean;
    nodeEditorOpen?: boolean;
}

export const RENAME_SAVE_CONFLICT_BLOCK_MESSAGE = '当前任务存在未处理的保存冲突，请先处理后再重命名';
export const RENAME_NODE_EDITOR_OPEN_MESSAGE = '请先关闭正在编辑的节点窗口后再重命名';
export const RENAME_SNAPSHOT_WRITE_FAIL_MESSAGE = '浏览器本地草稿备份失败（可能存储空间不足），为保护你的未保存修改已取消重命名';
export const RENAME_REOPEN_FAIL_FEEDBACK_DURATION_MS = 60_000;
export const RENAME_INFLIGHT_WAIT_TIMEOUT_MS = 8_000;

type RenameOp = Readonly<{
    seq: number;
    groupId: number;
    branch: string | null;
    branchScope: string;
    oldPath: string;
    newPath: string;
}>;

async function waitForSave(inFlight: NonNullable<DraftRenameGuardSnapshot['inFlightSavePromise']>) {
    const ctor = Promise as unknown as { withResolvers(): { promise: Promise<'timeout'>; resolve: (value: 'timeout') => void } };
    const timeout = ctor.withResolvers();
    const timer = window.setTimeout(() => timeout.resolve('timeout'), RENAME_INFLIGHT_WAIT_TIMEOUT_MS);
    try {
        return await Promise.race([inFlight, timeout.promise]);
    } finally {
        window.clearTimeout(timer);
    }
}

function getFlowNameFromPath(path: string, fallbackName: string) {
    const parts = path.replace(/\\/g, '/').split('/').filter(Boolean);
    const flowYamlIndex = parts.lastIndexOf('flow.yaml');
    if (flowYamlIndex > 0) {
        return parts[flowYamlIndex - 1];
    }
    return fallbackName;
}

function buildRenamedFlowPath(path: string, newName: string) {
    const parts = path.replace(/\\/g, '/').split('/').filter(Boolean);
    const flowYamlIndex = parts.lastIndexOf('flow.yaml');
    if (flowYamlIndex <= 0) {
        return path;
    }
    parts[flowYamlIndex - 1] = newName;
    return parts.join('/');
}

export function useOfflineTreeMutations({
    groupId,
    currentUserId = null,
    activeFlowPath,
    draftSession,
    defaultTimezone,
    refreshRepoTree,
    refreshDirectories,
    onTreeStructureChanged,
    openFlowDocument,
    leaveCurrentFlow,
    setActiveFlowPath,
    setDraftSession,
    showFeedback,
    resolveTreeNode,
    onFlowPathRenamed,
    getDraftRenameSnapshot,
    setDraftPersistencePaused,
    hasUnresolvedSaveConflict,
    nodeEditorOpen = false,
}: UseOfflineTreeMutationsParams) {
    const [newFlowDialogOpen, setNewFlowDialogOpen] = useState(false);
    const [newFlowName, setNewFlowName] = useState('');
    const [newFlowCreating, setNewFlowCreating] = useState(false);
    const [newFlowError, setNewFlowError] = useState('');
    const [newFlowParentPath, setNewFlowParentPath] = useState('');
    const [newFlowTimezone, setNewFlowTimezone] = useState(defaultTimezone || 'Asia/Shanghai');
    const [newFlowCrossGroupDependency, setNewFlowCrossGroupDependency] = useState<OfflineCrossGroupDependency>('ALLOW');
    const [newFlowOwnerUserId, setNewFlowOwnerUserId] = useState<number | null>(currentUserId ?? null);
    const [newFolderDialogOpen, setNewFolderDialogOpen] = useState(false);
    const [newFolderName, setNewFolderName] = useState('');
    const [newFolderCreating, setNewFolderCreating] = useState(false);
    const [newFolderError, setNewFolderError] = useState('');
    const [newFolderParentPath, setNewFolderParentPath] = useState('');
    const [newItemMenuOpen, setNewItemMenuOpen] = useState(false);
    const [contextMenuOpen, setContextMenuOpen] = useState(false);
    const [contextMenuPosition, setContextMenuPosition] = useState<{ x: number; y: number } | null>(null);
    const [contextMenuNode, setContextMenuNode] = useState<OfflineRepoTreeNode | null>(null);
    const [deleteFlowDialogOpen, setDeleteFlowDialogOpen] = useState(false);
    const [deleteFlowName, setDeleteFlowName] = useState('');
    const [deleteFlowPath, setDeleteFlowPath] = useState('');
    const [deleteFlowLoading, setDeleteFlowLoading] = useState(false);
    const [deleteFlowError, setDeleteFlowError] = useState('');
    const [deleteFolderDialogOpen, setDeleteFolderDialogOpen] = useState(false);
    const [deleteFolderName, setDeleteFolderName] = useState('');
    const [deleteFolderPath, setDeleteFolderPath] = useState('');
    const [deleteFolderLoading, setDeleteFolderLoading] = useState(false);
    const [renameFlowDialogOpen, setRenameFlowDialogOpenState] = useState(false);
    const [renameFlowName, setRenameFlowName] = useState('');
    const [renameFlowOriginalName, setRenameFlowOriginalName] = useState('');
    const [renameFlowPath, setRenameFlowPath] = useState('');
    const [renameFlowLoading, setRenameFlowLoading] = useState(false);
    const [renameFlowError, setRenameFlowError] = useState('');
    const renameOpSeqRef = useRef(0);
    const activeRenameOpRef = useRef<RenameOp | null>(null);
    const pausedByOpRef = useRef<RenameOp | null>(null);
    const readDraft = (): DraftRenameGuardSnapshot => getDraftRenameSnapshot?.() ?? {
        session: draftSession, activeFlowPath, nodeEditorOpen, isSaving: false, savingCount: 0,
        hasSaveConflict: !!hasUnresolvedSaveConflict, inFlightSavePromise: null,
    };
    const renameDeps = useRef({ readDraft, setDraftPersistencePaused, onFlowPathRenamed });
    renameDeps.current = { readDraft, setDraftPersistencePaused, onFlowPathRenamed };
    const scope = getDraftRenameSnapshot?.().scope;

    const setRenameFlowDialogOpen = useCallback((open: boolean) => {
        if (!open && activeRenameOpRef.current) return;
        setRenameFlowDialogOpenState(open);
    }, []);

    useEffect(() => {
        setRenameFlowLoading(false);
        setRenameFlowDialogOpenState(false);
        setRenameFlowError('');
        return () => {
            const op = activeRenameOpRef.current;
            activeRenameOpRef.current = null;
            if (op && pausedByOpRef.current === op) {
                pausedByOpRef.current = null;
                renameDeps.current.setDraftPersistencePaused?.(false);
            }
        };
    }, [groupId, scope]);
    const [renameFolderDialogOpen, setRenameFolderDialogOpen] = useState(false);
    const [renameFolderName, setRenameFolderName] = useState('');
    const [renameFolderOriginalName, setRenameFolderOriginalName] = useState('');
    const [renameFolderPath, setRenameFolderPath] = useState('');
    const [renameFolderLoading, setRenameFolderLoading] = useState(false);
    const currentRef = useRef({ groupId, activeFlowPath, draftSession, generation: 0 });
    currentRef.current = {
        groupId, activeFlowPath, draftSession,
        generation: currentRef.current.generation + (currentRef.current.groupId === groupId ? 0 : 1),
    };

    useEffect(() => {
        if (!contextMenuOpen) return;
        const dismiss = (event: KeyboardEvent) => {
            if (event.key === 'Escape') setContextMenuOpen(false);
        };
        document.addEventListener('keydown', dismiss);
        return () => document.removeEventListener('keydown', dismiss);
    }, [contextMenuOpen]);

    useEffect(() => {
        if (defaultTimezone) {
            setNewFlowTimezone(defaultTimezone);
        }
    }, [defaultTimezone]);

    const updateNewFlowName = useCallback((value: string) => {
        setNewFlowName(value);
        setNewFlowError('');
    }, []);

    const updateNewFlowParentPath = useCallback((value: string) => {
        setNewFlowParentPath(value);
        setNewFlowError('');
    }, []);

    const updateNewFolderName = useCallback((value: string) => {
        setNewFolderName(value);
        setNewFolderError('');
    }, []);

    const updateNewFolderParentPath = useCallback((value: string) => {
        setNewFolderParentPath(value);
        setNewFolderError('');
    }, []);

    const updateRenameFlowName = useCallback((value: string) => {
        setRenameFlowName(value);
        setRenameFlowError('');
    }, []);

    useEffect(() => {
        if (!newFlowDialogOpen) {
            setNewFlowOwnerUserId(currentUserId ?? null);
            setNewFlowError('');
        }
    }, [currentUserId, newFlowDialogOpen]);

    useEffect(() => {
        if (!newFolderDialogOpen) {
            setNewFolderError('');
        }
    }, [newFolderDialogOpen]);

    useEffect(() => {
        if (!renameFlowDialogOpen) {
            setRenameFlowError('');
        }
    }, [renameFlowDialogOpen]);

    const handleCreateFlow = useCallback(async () => {
        if (!groupId) return;
        const name = newFlowName;
        const nameError = validateFlowName(name);
        if (nameError) {
            setNewFlowError(nameError);
            return;
        }
        const path = buildNewFlowDocumentPath(newFlowParentPath, name);
        setNewFlowCreating(true);
        setNewFlowError('');
        try {
            await saveOfflineFlowDocument({
                groupId,
                path,
                documentHash: '',
                documentUpdatedAt: 0,
                stages: [],
                edges: [],
                layout: {},
                runtimeTimezone: newFlowTimezone || defaultTimezone || 'Asia/Shanghai',
                ...(newFlowOwnerUserId != null ? { ownerUserId: newFlowOwnerUserId } : {}),
                dependencyConfig: {
                    dependencies: [],
                    failurePolicy: 'CONTINUE',
                    crossGroupDependency: newFlowCrossGroupDependency,
                },
            });
            setNewFlowDialogOpen(false);
            setNewFlowName('');
            setNewFlowParentPath('');
            showFeedback({ tone: 'success', title: '任务创建成功', detail: '' });
            onTreeStructureChanged?.();
            if (refreshDirectories) {
                await refreshDirectories([getParentFolderApiPath(path)], { revealPath: path });
            } else {
                await refreshRepoTree();
            }
            await openFlowDocument(path);
        } catch (error) {
            const detail = getErrorMessage(error, '');
            setNewFlowError(detail || '创建任务失败');
            showFeedback({
                tone: 'error',
                title: '创建任务失败',
                detail,
            });
        } finally {
            setNewFlowCreating(false);
        }
    }, [defaultTimezone, groupId, newFlowName, newFlowOwnerUserId, newFlowParentPath, newFlowTimezone, newFlowCrossGroupDependency, onTreeStructureChanged, openFlowDocument, refreshDirectories, refreshRepoTree, showFeedback]);

    const handleCreateFolder = useCallback(async () => {
        if (!groupId || !newFolderName.trim()) return;
        const name = newFolderName.trim();
        const parentPath = newFolderParentPath ? `${newFolderParentPath}/${name}` : name;
        const folderPath = `_flows/${parentPath}`;
        setNewFolderCreating(true);
        setNewFolderError('');
        try {
            await createOfflineFolder(groupId, folderPath);
            setNewFolderDialogOpen(false);
            setNewFolderName('');
            setNewFolderParentPath('');
            showFeedback({ tone: 'success', title: '文件夹创建成功', detail: '' });
            if (refreshDirectories) {
                await refreshDirectories([getParentFolderApiPath(folderPath)], { revealPath: folderPath, includeRecent: false });
            } else {
                await refreshRepoTree();
            }
        } catch (error) {
            const detail = getErrorMessage(error, '');
            setNewFolderError(detail || '创建文件夹失败');
            showFeedback({
                tone: 'error',
                title: '创建文件夹失败',
                detail,
            });
        } finally {
            setNewFolderCreating(false);
        }
    }, [groupId, newFolderName, newFolderParentPath, refreshDirectories, refreshRepoTree, showFeedback]);

    const handleDeleteFlow = useCallback(async () => {
        if (!groupId || !deleteFlowPath) return;
        setDeleteFlowLoading(true);
        setDeleteFlowError('');
        try {
            await deleteOfflineFlow(groupId, deleteFlowPath);
            setDeleteFlowDialogOpen(false);
            removeRecoverySnapshot(groupId, deleteFlowPath);
            if (activeFlowPath === deleteFlowPath) {
                setActiveFlowPath(null);
                setDraftSession(null);
            }
            showFeedback({ tone: 'success', title: '任务已删除', detail: '' });
            onTreeStructureChanged?.();
            if (refreshDirectories) {
                await refreshDirectories([getParentFolderApiPath(deleteFlowPath)]);
            } else {
                await refreshRepoTree();
            }
        } catch (error) {
            setDeleteFlowError(getErrorMessage(error, '删除任务失败'));
            showFeedback({
                tone: 'error',
                title: '删除任务失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            setDeleteFlowLoading(false);
        }
    }, [activeFlowPath, deleteFlowPath, groupId, onTreeStructureChanged, refreshDirectories, refreshRepoTree, setActiveFlowPath, setDraftSession, showFeedback]);

    const handleRenameFlow = useCallback(async () => {
        if (activeRenameOpRef.current || !groupId || !renameFlowPath) return;
        const nameError = validateFlowName(renameFlowName);
        if (nameError) return setRenameFlowError(nameError);
        const oldPath = renameFlowPath;
        const newPath = buildRenamedFlowPath(oldPath, renameFlowName);
        if (oldPath === newPath) {
            setRenameFlowError('');
            setRenameFlowDialogOpenState(false);
            return;
        }
        const read = () => renameDeps.current.readDraft();
        const start = read();
        const active = start.session?.path === oldPath || start.activeFlowPath === oldPath;
        if (start.session?.conflict) {
            return setRenameFlowError('当前任务有未裁决的冲突草稿，请先选择「继续恢复稿」或「加载最新内容」处理后再重命名');
        }
        if (start.hasSaveConflict) return setRenameFlowError(RENAME_SAVE_CONFLICT_BLOCK_MESSAGE);
        if (active && start.nodeEditorOpen) return setRenameFlowError(RENAME_NODE_EDITOR_OPEN_MESSAGE);

        const branch = getActiveOfflineBranchForRequest(groupId);
        const branchScope = branch ?? 'main';
        if (active && start.branch && start.branch !== branchScope) return setRenameFlowError('任务分支已切换，请重新打开任务');
        const op: RenameOp = { seq: ++renameOpSeqRef.current, groupId, branch, branchScope, oldPath, newPath };
        const owns = () => activeRenameOpRef.current === op && read().scope === start.scope
            && getActiveOfflineBranchForRequest(groupId) === branch;
        activeRenameOpRef.current = op;
        setRenameFlowLoading(true);
        setRenameFlowError('');
        try {
            pausedByOpRef.current = op;
            renameDeps.current.setDraftPersistencePaused?.(true);
            if (start.inFlightSavePromise) {
                const outcome = await waitForSave(start.inFlightSavePromise);
                if (!owns() || start.epoch !== read().epoch) return;
                if (outcome === 'timeout') return setRenameFlowError('上一次保存请求长时间未返回，为避免与重命名冲突已取消本次操作，请稍后重试');
                if (outcome === 'conflict' || read().hasSaveConflict || read().session?.conflict) {
                    return setRenameFlowError('任务在保存时遇到版本冲突，请先处理冲突后再重命名');
                }
            }
            const before = read();
            const session = before.session?.path === oldPath && before.session.baseDocument.groupId === groupId ? before.session : null;
            const backup = session ? buildRecoverySnapshotFromSession(session, Date.now()) : readRecoverySnapshot(groupId, oldPath, branchScope);
            if (session && backup && !writeRecoverySnapshot(groupId, oldPath, backup, branchScope)) {
                return setRenameFlowError(RENAME_SNAPSHOT_WRITE_FAIL_MESSAGE);
            }
            const candidate = backup && (!session || hasFlowDraftChanges(session))
                ? { ...backup, document: relocateFlowDocument(backup.document, newPath), requiresConfirmation: true }
                : null;
            try {
                await moveOfflineFlow(groupId, oldPath, newPath, { branch: branchScope });
            } catch (error) {
                if (!owns()) return;
                const detail = getErrorMessage(error, '重命名任务失败');
                setRenameFlowError(detail);
                showFeedback({ tone: 'error', title: '重命名任务失败', detail });
                return;
            }
            if (!owns()) return;
            setRenameFlowDialogOpenState(false);
            if (session) before.markMovedAway?.();
            // 先建立 B 可发现的恢复入口，再等网络。此时从未见过 B 的 hash。
            const copied = !candidate || writeRecoverySnapshot(groupId, newPath, candidate, branchScope);
            let protectedCopy = copied;
            let feedback: FeedbackPayload = { tone: 'success', title: '任务已重命名', detail: renameFlowOriginalName + ' → ' + renameFlowName };
            const stillOld = () => read().epoch === before.epoch && read().activeFlowPath === oldPath;
            let superseded = false;
            if (session && stillOld()) {
                const opened = await openFlowDocument(newPath, {
                    branch: branchScope, preferRecoverySnapshot: false, force: true, skipLeaveCurrent: true,
                    rename: { base: session.baseDocument, candidate },
                    canApply: () => owns() && stillOld(),
                    onSuperseded: () => { superseded = true; },
                }).catch(() => false);
                if (!owns()) return;
                const next = read().session;
                if (opened && !superseded && next?.path === newPath) {
                    if (next.conflict) {
                        feedback = { tone: 'info', title: '任务重命名期间远端内容有其他更新', detail: '请在画布选择继续恢复稿（将覆盖远端）或加载最新内容' };
                    } else if (hasFlowDraftChanges(next)) {
                        protectedCopy = copied && writeRecoverySnapshot(groupId, newPath, buildRecoverySnapshotFromSession(next, Date.now()), branchScope);
                    } else if (copied) {
                        removeRecoverySnapshot(groupId, newPath, branchScope);
                    }
                    if (protectedCopy) removeRecoverySnapshot(groupId, oldPath, branchScope);
                } else if (!superseded && stillOld()) {
                    setDraftSession(null);
                    setActiveFlowPath(null);
                    feedback = { tone: 'error', title: '任务已重命名为 ' + renameFlowName + '，但画布重新打开失败，请点击左侧新任务重试打开',
                        detail: candidate ? '打开后请按页面提示恢复本地未保存修改' : '' };
                }
            } else if (copied && backup && !session) {
                removeRecoverySnapshot(groupId, oldPath, branchScope);
            }
            if (!protectedCopy) {
                feedback = { tone: 'error', title: '任务已重命名，但新路径草稿备份失败', detail: '未保存的草稿仍保存在浏览器原路径恢复键中，请勿清除本地数据' };
            }
            if (!superseded) renameDeps.current.onFlowPathRenamed?.(oldPath, newPath);
            try {
                if (refreshDirectories) {
                    await refreshDirectories([getParentFolderApiPath(oldPath), getParentFolderApiPath(newPath)], {
                        revealPath: read().activeFlowPath === newPath ? newPath : undefined, silent: true,
                    });
                } else await refreshRepoTree();
            } catch {
                // 目录刷新失败不能覆盖已完成的改名结果。
            }
            if (!owns()) return;
            if (feedback.tone === 'success') showFeedback(feedback);
            else showFeedback(feedback, RENAME_REOPEN_FAIL_FEEDBACK_DURATION_MS);
        } finally {
            if (pausedByOpRef.current === op) {
                pausedByOpRef.current = null;
                renameDeps.current.setDraftPersistencePaused?.(false);
            }
            if (activeRenameOpRef.current === op) {
                activeRenameOpRef.current = null;
                setRenameFlowLoading(false);
            }
        }
    }, [groupId, openFlowDocument, refreshDirectories, refreshRepoTree, renameFlowName, renameFlowOriginalName, renameFlowPath, setActiveFlowPath, setDraftSession, showFeedback]);

    const handleDeleteFolder = useCallback(async () => {
        if (!groupId || !deleteFolderPath) return;
        setDeleteFolderLoading(true);
        try {
            await deleteOfflineFolder(groupId, deleteFolderPath);
            setDeleteFolderDialogOpen(false);
            removeFolderRecoverySnapshots(groupId, deleteFolderPath);
            const nextState = clearDeletedFolderDraftState({
                activeFlowPath,
                deleteFolderPath,
                draftSession,
                leaveCurrentFlow,
            });
            setActiveFlowPath(nextState.activeFlowPath);
            setDraftSession(nextState.draftSession);
            showFeedback({ tone: 'success', title: '文件夹已删除', detail: '' });
            onTreeStructureChanged?.();
            if (refreshDirectories) {
                await refreshDirectories([getParentFolderApiPath(deleteFolderPath)], {
                    removePrefixes: [deleteFolderPath],
                });
            } else {
                await refreshRepoTree();
            }
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '删除文件夹失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            setDeleteFolderLoading(false);
        }
    }, [activeFlowPath, deleteFolderPath, draftSession, groupId, leaveCurrentFlow, onTreeStructureChanged, refreshDirectories, refreshRepoTree, setActiveFlowPath, setDraftSession, showFeedback]);

    const handleRenameFolder = useCallback(async () => {
        if (!groupId || !renameFolderPath || !renameFolderName.trim()) return;
        const newName = renameFolderName.trim();
        setRenameFolderLoading(true);
        try {
            const oldPath = renameFolderPath;
            const parts = oldPath.split('/');
            parts[parts.length - 1] = newName;
            const newPath = parts.join('/');
            await moveOfflineFolder(groupId, oldPath, newPath);
            setRenameFolderDialogOpen(false);

            if (draftSession?.path && draftSession.path.startsWith(`${oldPath}/`)) {
                leaveCurrentFlow(draftSession);
                setDraftSession(null);
            }
            moveFolderRecoverySnapshots(groupId, oldPath, newPath);

            const refreshedPath = activeFlowPath && activeFlowPath.startsWith(`${oldPath}/`)
                ? activeFlowPath.replace(oldPath, newPath)
                : null;
            if (refreshedPath) {
                setActiveFlowPath(refreshedPath);
                await openFlowDocument(refreshedPath);
            }

            showFeedback({ tone: 'success', title: '文件夹已重命名', detail: `${renameFolderOriginalName} → ${newName}` });
            if (refreshDirectories) {
                await refreshDirectories([getParentFolderApiPath(oldPath), getParentFolderApiPath(newPath)], {
                    removePrefixes: [oldPath, newPath],
                    revealPath: refreshedPath ?? undefined,
                });
            } else {
                await refreshRepoTree();
            }
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '重命名文件夹失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            setRenameFolderLoading(false);
        }
    }, [
        activeFlowPath,
        draftSession,
        groupId,
        leaveCurrentFlow,
        openFlowDocument,
        refreshDirectories,
        refreshRepoTree,
        renameFolderName,
        renameFolderOriginalName,
        renameFolderPath,
        setActiveFlowPath,
        setDraftSession,
        showFeedback,
    ]);

    const handleContextMenu = useCallback((node: OfflineRepoTreeNode, position: { x: number; y: number }) => {
        setContextMenuPosition(position);
        setContextMenuNode(node);
        setContextMenuOpen(true);
    }, []);

    const handleCopyFlowName = useCallback(async (node: OfflineRepoTreeNode) => {
        setContextMenuOpen(false);
        try {
            await navigator.clipboard.writeText(node.name);
            showFeedback({ tone: 'success', title: '任务名称已复制', detail: '' });
        } catch {
            showFeedback({
                tone: 'error',
                title: '复制失败',
                detail: '请检查浏览器剪贴板权限',
            });
        }
    }, [showFeedback]);

    const handleMoveNode = useCallback(async (sourceTreePath: string, newTreePath: string) => {
        if (!groupId) return;
        const node = resolveTreeNode(sourceTreePath);
        if (!node || node.kind === 'ROOT') return;
        const generation = currentRef.current.generation;
        const isCurrent = () => currentRef.current.generation === generation;
        const isFlow = node.kind === 'FLOW';
        const toApiPath = isFlow ? treePathToFlowApiPath : treePathToFolderApiPath;
        const oldPath = toApiPath(sourceTreePath);
        const newPath = toApiPath(newTreePath);
        const containsPath = (path: string | null | undefined) => !!path
            && (isFlow ? path === oldPath : path.startsWith(`${oldPath}/`));

        try {
            await (isFlow ? moveOfflineFlow : moveOfflineFolder)(groupId, oldPath, newPath);
            const current = currentRef.current;
            if (isCurrent() && current.draftSession && containsPath(current.draftSession.path)) {
                leaveCurrentFlow(current.draftSession);
                setDraftSession(null);
            }
            if (isFlow) moveRecoverySnapshot(groupId, oldPath, newPath);
            else moveFolderRecoverySnapshots(groupId, oldPath, newPath);
            if (!isCurrent()) return;

            const reopenedPath = containsPath(current.activeFlowPath)
                ? newPath + current.activeFlowPath!.slice(oldPath.length)
                : null;
            if (reopenedPath) setActiveFlowPath(reopenedPath);
            showFeedback({ tone: 'success', title: isFlow ? '任务已移动' : '文件夹已移动', detail: node.name });
            if (refreshDirectories) {
                await refreshDirectories(
                    [getParentFolderApiPath(oldPath), getParentFolderApiPath(newPath)],
                    {
                        removePrefixes: isFlow ? undefined : [oldPath, newPath],
                        revealPath: reopenedPath ?? undefined,
                    },
                );
            } else {
                await refreshRepoTree();
            }
            if (isCurrent() && reopenedPath && (currentRef.current.activeFlowPath === reopenedPath
                || currentRef.current.activeFlowPath === current.activeFlowPath)) {
                await openFlowDocument(reopenedPath);
            }
        } catch (error) {
            if (!isCurrent()) return;
            showFeedback({
                tone: 'error',
                title: isFlow ? '移动任务失败' : '移动文件夹失败',
                detail: getErrorMessage(error, ''),
            });
            if (refreshDirectories) {
                await refreshDirectories([getParentFolderApiPath(oldPath), getParentFolderApiPath(newPath)]);
            } else {
                await refreshRepoTree();
            }
        }
    }, [groupId, leaveCurrentFlow, openFlowDocument, refreshDirectories, refreshRepoTree, resolveTreeNode, setActiveFlowPath, setDraftSession, showFeedback]);

    const openNewFlowDialogFromContext = useCallback((node: OfflineRepoTreeNode) => {
        setContextMenuOpen(false);
        const relativePath = toFlowRelativeParent(node.path);
        setNewFlowParentPath(relativePath);
        setNewFlowName('');
        setNewFlowError('');
        setNewFlowTimezone(defaultTimezone || 'Asia/Shanghai');
        setNewFlowCrossGroupDependency('ALLOW');
        setNewFlowOwnerUserId(currentUserId ?? null);
        setNewFlowDialogOpen(true);
    }, [currentUserId, defaultTimezone]);

    const openNewFolderDialogFromContext = useCallback((node: OfflineRepoTreeNode) => {
        setContextMenuOpen(false);
        const relativePath = node.path.replace(/^_flows\/?/, '');
        setNewFolderParentPath(relativePath);
        setNewFolderName('');
        setNewFolderError('');
        setNewFolderDialogOpen(true);
    }, []);

    const openDeleteFlowDialogFromContext = useCallback((node: OfflineRepoTreeNode) => {
        setContextMenuOpen(false);
        setDeleteFlowPath(node.path);
        setDeleteFlowError('');
        setDeleteFlowName(getFlowNameFromPath(node.path, node.name));
        setDeleteFlowDialogOpen(true);
    }, []);

    const openDeleteFolderDialogFromContext = useCallback((node: OfflineRepoTreeNode) => {
        setContextMenuOpen(false);
        setDeleteFolderPath(node.path);
        setDeleteFolderName(node.name);
        setDeleteFolderDialogOpen(true);
    }, []);

    const openRenameFlowDialogFromContext = useCallback((node: OfflineRepoTreeNode) => {
        setContextMenuOpen(false);
        setRenameFlowPath(node.path);
        const originalName = getFlowNameFromPath(node.path, node.name);
        setRenameFlowOriginalName(originalName);
        setRenameFlowName(originalName);
        setRenameFlowError('');
        setRenameFlowDialogOpen(true);
    }, [setRenameFlowDialogOpen]);

    const openRenameFolderDialogFromContext = useCallback((node: OfflineRepoTreeNode) => {
        setContextMenuOpen(false);
        setRenameFolderPath(node.path);
        setRenameFolderOriginalName(node.name);
        setRenameFolderName(node.name);
        setRenameFolderDialogOpen(true);
    }, []);

    const openRootNewFlowDialog = useCallback(() => {
        setNewFlowParentPath('');
        setNewFlowName('');
        setNewFlowError('');
        setNewFlowTimezone(defaultTimezone || 'Asia/Shanghai');
        setNewFlowCrossGroupDependency('ALLOW');
        setNewFlowOwnerUserId(currentUserId ?? null);
        setNewFlowDialogOpen(true);
    }, [currentUserId, defaultTimezone]);

    return {
        newFlowDialogOpen,
        setNewFlowDialogOpen,
        newFlowName,
        setNewFlowName: updateNewFlowName,
        newFlowTimezone,
        setNewFlowTimezone,
        newFlowCrossGroupDependency,
        setNewFlowCrossGroupDependency,
        newFlowOwnerUserId,
        setNewFlowOwnerUserId,
        newFlowCreating,
        newFlowError,
        newFlowParentPath,
        setNewFlowParentPath: updateNewFlowParentPath,
        newFolderDialogOpen,
        setNewFolderDialogOpen,
        newFolderName,
        setNewFolderName: updateNewFolderName,
        newFolderCreating,
        newFolderError,
        newFolderParentPath,
        setNewFolderParentPath: updateNewFolderParentPath,
        newItemMenuOpen,
        setNewItemMenuOpen,
        contextMenuOpen,
        setContextMenuOpen,
        contextMenuPosition,
        contextMenuNode,
        deleteFlowDialogOpen,
        setDeleteFlowDialogOpen,
        deleteFlowName,
        deleteFlowPath,
        deleteFlowLoading,
        deleteFlowError,
        deleteFolderDialogOpen,
        setDeleteFolderDialogOpen,
        deleteFolderName,
        deleteFolderPath,
        deleteFolderLoading,
        renameFlowDialogOpen,
        setRenameFlowDialogOpen,
        renameFlowName,
        setRenameFlowName: updateRenameFlowName,
        renameFlowOriginalName,
        renameFlowPath,
        renameFlowLoading,
        renameFlowInProgress: renameFlowLoading,
        renameFlowError,
        renameFolderDialogOpen,
        setRenameFolderDialogOpen,
        renameFolderName,
        setRenameFolderName,
        renameFolderOriginalName,
        renameFolderPath,
        renameFolderLoading,
        handleCreateFlow,
        handleCreateFolder,
        handleDeleteFlow,
        handleRenameFlow,
        handleDeleteFolder,
        handleRenameFolder,
        handleContextMenu,
        handleCopyFlowName,
        handleMoveNode,
        openNewFlowDialogFromContext,
        openNewFolderDialogFromContext,
        openDeleteFlowDialogFromContext,
        openDeleteFolderDialogFromContext,
        openRenameFlowDialogFromContext,
        openRenameFolderDialogFromContext,
        openRootNewFlowDialog,
    };
}

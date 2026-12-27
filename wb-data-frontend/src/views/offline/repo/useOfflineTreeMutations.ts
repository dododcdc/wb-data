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
    mergeLocalDraftOntoServerSession,
    type FlowDraftSession,
} from '../draft/flowDraftController';
import {
    moveFolderRecoverySnapshots,
    moveRecoverySnapshot,
    readRecoverySnapshot,
    removeFolderRecoverySnapshots,
    removeRecoverySnapshot,
    writeRecoverySnapshot,
    type RecoverySnapshot,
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
    hasIncompleteTransferDraft?: boolean;
    nodeEditorOpen?: boolean;
}

export const RENAME_SAVE_CONFLICT_BLOCK_MESSAGE = '当前任务存在未处理的保存冲突，请先处理后再重命名';
export const RENAME_NODE_EDITOR_OPEN_MESSAGE = '请先关闭正在编辑的节点窗口后再重命名';
export const RENAME_SNAPSHOT_WRITE_FAIL_MESSAGE = '本地草稿快照写入失败，为保护未保存内容已取消重命名';
export const RENAME_REOPEN_FAIL_FEEDBACK_DURATION_MS = 60_000;
export const RENAME_INFLIGHT_WAIT_TIMEOUT_MS = 8_000;

const promiseWithResolversCtor = Promise as unknown as {
    withResolvers(): { promise: Promise<void>; resolve: () => void };
};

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
    flushPendingDraftIfDirty,
    onFlowPathRenamed,
    getDraftRenameSnapshot,
    setDraftPersistencePaused,
    hasUnresolvedSaveConflict,
    hasIncompleteTransferDraft,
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
    const [renameFlowInProgress, setRenameFlowInProgress] = useState(false);
    const [renameFlowError, setRenameFlowError] = useState('');
    const renameOpSeqRef = useRef(0);
    const renameOpRef = useRef<{ seq: number; groupId: number; generation: number; branch: string | null } | null>(null);
    const renameInProgressRef = useRef(false);
    const pausedBySeqRef = useRef<number | null>(null);
    const mountedRef = useRef(true);
    const latestRenameDepsRef = useRef({
        activeFlowPath,
        draftSession,
        flushPendingDraftIfDirty,
        onFlowPathRenamed,
        getDraftRenameSnapshot,
        setDraftPersistencePaused,
        hasUnresolvedSaveConflict,
        hasIncompleteTransferDraft,
        nodeEditorOpen,
        setActiveFlowPath,
        setDraftSession,
    });
    latestRenameDepsRef.current = {
        activeFlowPath,
        draftSession,
        flushPendingDraftIfDirty,
        onFlowPathRenamed,
        getDraftRenameSnapshot,
        setDraftPersistencePaused,
        hasUnresolvedSaveConflict,
        hasIncompleteTransferDraft,
        nodeEditorOpen,
        setActiveFlowPath,
        setDraftSession,
    };
    const renameHandledGroupRef = useRef(groupId);

    const setRenameFlowDialogOpen = useCallback((open: boolean) => {
        if (!open && renameInProgressRef.current) return;
        setRenameFlowDialogOpenState(open);
    }, []);

    useEffect(() => {
        mountedRef.current = true;
        return () => {
            mountedRef.current = false;
            renameOpSeqRef.current += 1;
            renameInProgressRef.current = false;
            if (pausedBySeqRef.current !== null) {
                pausedBySeqRef.current = null;
                latestRenameDepsRef.current.setDraftPersistencePaused?.(false);
            }
        };
    }, []);

    useEffect(() => {
        if (renameHandledGroupRef.current === groupId) return;
        renameHandledGroupRef.current = groupId;
        // 切组/切环境：立即作废旧改名序号并释放持久化暂停锁，防止残留锁卡死新组自动保存
        renameOpSeqRef.current += 1;
        pausedBySeqRef.current = null;
        latestRenameDepsRef.current.setDraftPersistencePaused?.(false);
        renameInProgressRef.current = false;
        setRenameFlowLoading(false);
        setRenameFlowInProgress(false);
        setRenameFlowDialogOpenState(false);
        setRenameFlowError('');
    }, [groupId]);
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
        if (renameInProgressRef.current) return;
        const newName = renameFlowName;
        const nameError = validateFlowName(newName);
        if (nameError) {
            setRenameFlowError(nameError);
            return;
        }
        if (!groupId || !renameFlowPath) return;
        const oldPath = renameFlowPath;
        const newPath = buildRenamedFlowPath(oldPath, newName);
        if (oldPath === newPath) {
            // 同名直接无操作成功：不暂停、不等待、不 move、不重开、不清快照。
            setRenameFlowError('');
            setRenameFlowDialogOpenState(false);
            return;
        }

        const opGroupId = groupId;
        const opGeneration = currentRef.current.generation;
        const opBranch = getActiveOfflineBranchForRequest(opGroupId);
        const branchScope = opBranch ?? 'main';
        const originalName = renameFlowOriginalName;

        const readLiveSnap = (): DraftRenameGuardSnapshot => {
            const deps = latestRenameDepsRef.current;
            if (deps.getDraftRenameSnapshot) return deps.getDraftRenameSnapshot();
            return {
                session: deps.draftSession,
                activeFlowPath: deps.activeFlowPath,
                isSaving: false,
                hasSaveConflict: Boolean(deps.hasUnresolvedSaveConflict),
                hasIncompleteTransferDraft: Boolean(deps.hasIncompleteTransferDraft),
                hasPendingDraftChanges: false,
                nodeEditorOpen: deps.nodeEditorOpen,
                inFlightSavePromise: null,
                savingCount: 0,
            };
        };

        // 前置守卫只拦真正危险的情况：服务端版本保存冲突、节点编辑器窗口正打开。
        // 普通脏草稿、stale-recovery 本地稿、未完成 transferDraft 都通过本地快照随身带走自救。
        const startSnap = readLiveSnap();
        const touchesOpenSession = startSnap.session?.path === oldPath || startSnap.activeFlowPath === oldPath;
        if (touchesOpenSession && startSnap.hasSaveConflict) {
            setRenameFlowError(RENAME_SAVE_CONFLICT_BLOCK_MESSAGE);
            return;
        }
        if (touchesOpenSession && startSnap.nodeEditorOpen) {
            setRenameFlowError(RENAME_NODE_EDITOR_OPEN_MESSAGE);
            return;
        }

        const seq = ++renameOpSeqRef.current;
        renameOpRef.current = { seq, groupId: opGroupId, generation: opGeneration, branch: opBranch };
        renameInProgressRef.current = true;
        setRenameFlowLoading(true);
        setRenameFlowInProgress(true);
        setRenameFlowError('');

        const isSeqActive = () => mountedRef.current
            && renameOpSeqRef.current === seq
            && renameOpRef.current?.seq === seq;
        const canContinue = () => isSeqActive()
            && currentRef.current.groupId === opGroupId
            && currentRef.current.generation === opGeneration
            && getActiveOfflineBranchForRequest(opGroupId) === opBranch;

        try {
            // 1. 立即暂停自动保存与持久化写入（不往旧路径发任何新 PUT）。
            pausedBySeqRef.current = seq;
            latestRenameDepsRef.current.setDraftPersistencePaused?.(true);

            // 2. 只等待「已在途」的保存 Promise settle（失败也不中止），带超时保护。
            const inFlight = readLiveSnap().inFlightSavePromise;
            if (inFlight) {
                const timeoutDeferred = promiseWithResolversCtor.withResolvers();
                const timeoutId = window.setTimeout(timeoutDeferred.resolve, RENAME_INFLIGHT_WAIT_TIMEOUT_MS);
                try {
                    await Promise.race([
                        inFlight.then(() => undefined, () => undefined),
                        timeoutDeferred.promise,
                    ]);
                } finally {
                    window.clearTimeout(timeoutId);
                }
            }
            if (!canContinue()) return;

            // 在途保存若引发未裁决 409 版本冲突则仍拒绝；中文名 400 失败不会置 hasSaveConflict，继续自救。
            if (touchesOpenSession && readLiveSnap().hasSaveConflict) {
                setRenameFlowError(RENAME_SAVE_CONFLICT_BLOCK_MESSAGE);
                return;
            }

            // 3. move 前先把最新 workingDraft（含未保存 SQL/节点/layout/transferDraft）写入本地恢复快照并读回校验。
            let preMoveSnapshot: RecoverySnapshot | null = null;
            let snapshotHadUnsaved = false;
            const beforeSnapshotSnap = readLiveSnap();
            const currentSession = beforeSnapshotSnap.session;
            if (currentSession && currentSession.path === oldPath && currentSession.baseDocument.groupId === opGroupId) {
                snapshotHadUnsaved = hasFlowDraftChanges(currentSession);
                const localSnapshot = buildRecoverySnapshotFromSession(currentSession, Date.now());
                writeRecoverySnapshot(opGroupId, oldPath, localSnapshot, branchScope);
                preMoveSnapshot = readRecoverySnapshot(opGroupId, oldPath, branchScope);
                if (!preMoveSnapshot) {
                    setRenameFlowError(RENAME_SNAPSHOT_WRITE_FAIL_MESSAGE);
                    return;
                }
            }

            if (!canContinue()) return;

            // 4. 执行服务端 move（独立 try/catch，失败只报移动失败、不进入后处理）。
            try {
                await moveOfflineFlow(opGroupId, oldPath, newPath);
            } catch (error) {
                if (canContinue()) {
                    const detail = getErrorMessage(error, '');
                    setRenameFlowError(detail || '重命名任务失败');
                    showFeedback({ tone: 'error', title: '重命名任务失败', detail });
                }
                return;
            }

            // 5. move 成功后的独立后处理段（自身捕获异常，绝不重发 move 或回「移动失败」分支）。
            let resultFeedback: FeedbackPayload = {
                tone: 'success',
                title: '任务已重命名',
                detail: `${originalName} → ${newName}`,
            };
            let resultFeedbackDuration: number | undefined;
            try {
                if (!canContinue()) return;

                setRenameFlowDialogOpenState(false);
                setRenameFlowError('');

                const beforeOpenSnap = readLiveSnap();
                const activeStillOld = beforeOpenSnap.activeFlowPath === oldPath
                    && (!beforeOpenSnap.session || beforeOpenSnap.session.baseDocument.groupId === opGroupId);

                if (activeStillOld) {
                    let supersededByNewer = false;
                    let opened = false;
                    try {
                        opened = await openFlowDocument(newPath, {
                            preferRecoverySnapshot: false,
                            force: true,
                            canLeaveDirty: true,
                            skipLeaveCurrent: true,
                            onSuperseded: () => { supersededByNewer = true; },
                            canApply: () => {
                                const ok = canContinue() && readLiveSnap().activeFlowPath === oldPath;
                                if (!ok && canContinue()) supersededByNewer = true;
                                return ok;
                            },
                        });
                    } catch {
                        opened = false;
                    }
                    if (!canContinue()) return;

                    const afterOpenSnap = readLiveSnap();
                    const sessionTakenOver = opened === true
                        && !supersededByNewer
                        && afterOpenSnap.session?.path === newPath;

                    if (sessionTakenOver) {
                        // 仅当本地草稿相对旧基线确有未保存修改时才叠加；干净草稿保持服务端新文档 dirty=false。
                        if (preMoveSnapshot && snapshotHadUnsaved) {
                            latestRenameDepsRef.current.setDraftSession((current) => (
                                current && current.path === newPath && current.baseDocument.groupId === opGroupId
                                    ? mergeLocalDraftOntoServerSession(current, preMoveSnapshot.document)
                                    : current
                            ));
                            const mergedSession = readLiveSnap().session;
                            if (mergedSession && mergedSession.path === newPath && hasFlowDraftChanges(mergedSession)) {
                                writeRecoverySnapshot(
                                    opGroupId,
                                    newPath,
                                    buildRecoverySnapshotFromSession(mergedSession, Date.now()),
                                    branchScope,
                                );
                            }
                        }
                        // 新会话确认接管后才清理旧路径恢复键
                        removeRecoverySnapshot(opGroupId, oldPath, branchScope);
                        latestRenameDepsRef.current.onFlowPathRenamed?.(oldPath, newPath);
                    } else if (supersededByNewer || afterOpenSnap.activeFlowPath !== oldPath) {
                        // 被更新的打开请求（如用户点了 C）取代或用户已切走：绝不清会话、不备份当前会话、不发重开失败提示。
                        if (preMoveSnapshot) {
                            writeRecoverySnapshot(opGroupId, oldPath, preMoveSnapshot, branchScope);
                        }
                        moveRecoverySnapshot(opGroupId, oldPath, newPath, branchScope);
                        if (!supersededByNewer) {
                            latestRenameDepsRef.current.onFlowPathRenamed?.(oldPath, newPath);
                        }
                    } else {
                        // 确实因 GET 失败且当前操作仍有效：保留旧快照/可恢复副本，清死路径画布指针，给持久失败提示。
                        if (!readRecoverySnapshot(opGroupId, oldPath, branchScope) && preMoveSnapshot) {
                            writeRecoverySnapshot(opGroupId, oldPath, preMoveSnapshot, branchScope);
                        }
                        latestRenameDepsRef.current.setDraftSession(null);
                        latestRenameDepsRef.current.setActiveFlowPath(null);
                        latestRenameDepsRef.current.onFlowPathRenamed?.(oldPath, newPath);
                        resultFeedback = {
                            tone: 'error',
                            title: `任务已重命名为 ${newName}，但画布重新打开失败，请点击左侧新任务重试打开`,
                            detail: '',
                        };
                        resultFeedbackDuration = RENAME_REOPEN_FAIL_FEEDBACK_DURATION_MS;
                    }
                } else {
                    // 非激活任务改名不抢当前画布 C，迁移本地恢复快照到 newPath。
                    moveRecoverySnapshot(opGroupId, oldPath, newPath, branchScope);
                    latestRenameDepsRef.current.onFlowPathRenamed?.(oldPath, newPath);
                }
            } catch {
                // 后处理自身异常不回到移动失败分支。
            }

            // 目录/状态刷新放在结果提示之前并传 silent，确保最终单槽提示一定是重命名的主结果。
            try {
                if (refreshDirectories) {
                    await refreshDirectories([getParentFolderApiPath(oldPath), getParentFolderApiPath(newPath)], {
                        revealPath: readLiveSnap().activeFlowPath === newPath ? newPath : undefined,
                        silent: true,
                    });
                } else {
                    await refreshRepoTree();
                }
            } catch {
                // 忽略刷新异常，统一由下方主结果提示呈现。
            }

            if (resultFeedbackDuration !== undefined) {
                showFeedback(resultFeedback, resultFeedbackDuration);
            } else {
                showFeedback(resultFeedback);
            }
        } finally {
            if (pausedBySeqRef.current === seq) {
                pausedBySeqRef.current = null;
                latestRenameDepsRef.current.setDraftPersistencePaused?.(false);
            }
            if (renameOpRef.current?.seq === seq) {
                renameOpRef.current = null;
            }
            if (mountedRef.current) {
                renameInProgressRef.current = false;
                setRenameFlowLoading(false);
                setRenameFlowInProgress(false);
            }
        }
    }, [groupId, openFlowDocument, refreshDirectories, refreshRepoTree, renameFlowName, renameFlowOriginalName, renameFlowPath, showFeedback]);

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
        renameFlowInProgress,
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

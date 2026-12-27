import { useCallback, useEffect, useRef, useState } from 'react';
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
import { clearDeletedFolderDraftState } from '../draft/deletedFolderDraftState';
import type { FlowDraftSession } from '../draft/flowDraftController';
import {
    moveFolderRecoverySnapshots,
    moveRecoverySnapshot,
    removeFolderRecoverySnapshots,
    removeRecoverySnapshot,
} from '../draft/recoverySnapshotStore';
import type { OpenFlowDocumentOptions } from '../draft/useFlowEditingSession';
import { validateFlowName } from './flowNameValidation';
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
    setDraftSession: (session: FlowDraftSession | null) => void;
    showFeedback: (payload: FeedbackPayload) => void;
    resolveTreeNode: (treePath: string) => OfflineRepoTreeNode | null;
    flushPendingDraftIfDirty?: () => Promise<boolean>;
    onFlowPathRenamed?: (oldPath: string, newPath: string) => void;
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
    flushPendingDraftIfDirty,
    onFlowPathRenamed,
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
    const [renameFlowDialogOpen, setRenameFlowDialogOpen] = useState(false);
    const [renameFlowName, setRenameFlowName] = useState('');
    const [renameFlowOriginalName, setRenameFlowOriginalName] = useState('');
    const [renameFlowPath, setRenameFlowPath] = useState('');
    const [renameFlowLoading, setRenameFlowLoading] = useState(false);
    const [renameFlowError, setRenameFlowError] = useState('');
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
        if (!groupId || !newFlowName.trim()) return;
        const name = newFlowName.trim();
        const nameError = validateFlowName(name);
        if (nameError) {
            setNewFlowError(nameError);
            return;
        }
        const parentPathClean = newFlowParentPath.replace(/^_flows\/?/, '');
        const parentPath = parentPathClean ? `${parentPathClean}/${name}` : name;
        const path = `_flows/${parentPath}/flow.yaml`;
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
        if (!groupId || !renameFlowPath || !renameFlowName.trim()) return;
        const newName = renameFlowName.trim();
        const nameError = validateFlowName(newName);
        if (nameError) {
            setRenameFlowError(nameError);
            return;
        }
        setRenameFlowLoading(true);
        setRenameFlowError('');
        try {
            const oldPath = renameFlowPath;
            const newPath = buildRenamedFlowPath(oldPath, newName);
            // 重命名前先把未落盘的草稿写回旧路径，避免移动后草稿丢失。
            if (draftSession?.path === oldPath && flushPendingDraftIfDirty) {
                try {
                    await flushPendingDraftIfDirty();
                } catch {
                    // 落盘失败不阻断重命名：恢复快照仍会保留本地改动。
                }
            }
            await moveOfflineFlow(groupId, oldPath, newPath);
            setRenameFlowDialogOpen(false);
            if (activeFlowPath === oldPath) {
                // 保留旧会话直到 openFlowDocument 执行：这样它会走「切换任务」分支，
                // 重置执行/调度状态并以新 flowId 重新载入新路径的任务文档。
                setActiveFlowPath(newPath);
                const opened = await openFlowDocument(newPath, {
                    preferRecoverySnapshot: false,
                    force: true,
                    canLeaveDirty: true,
                });
                removeRecoverySnapshot(groupId, oldPath);
                if (!opened) {
                    // 新路径文档加载失败时清掉仍指向旧路径的会话，避免后续编辑把已移动的旧目录重建出来。
                    setDraftSession(null);
                }
            } else {
                moveRecoverySnapshot(groupId, oldPath, newPath);
                if (draftSession?.path === oldPath) {
                    setDraftSession(null);
                    removeRecoverySnapshot(groupId, oldPath);
                }
            }
            if (newPath !== oldPath) {
                onFlowPathRenamed?.(oldPath, newPath);
            }
            showFeedback({ tone: 'success', title: '任务已重命名', detail: `${renameFlowOriginalName} → ${newName}` });
            if (refreshDirectories) {
                await refreshDirectories([getParentFolderApiPath(oldPath), getParentFolderApiPath(newPath)], {
                    revealPath: activeFlowPath === oldPath ? newPath : undefined,
                });
            } else {
                await refreshRepoTree();
            }
        } catch (error) {
            const detail = getErrorMessage(error, '');
            setRenameFlowError(detail || '重命名任务失败');
            showFeedback({
                tone: 'error',
                title: '重命名任务失败',
                detail,
            });
        } finally {
            setRenameFlowLoading(false);
        }
    }, [
        activeFlowPath,
        draftSession,
        flushPendingDraftIfDirty,
        groupId,
        onFlowPathRenamed,
        openFlowDocument,
        refreshDirectories,
        refreshRepoTree,
        renameFlowName,
        renameFlowOriginalName,
        renameFlowPath,
        setActiveFlowPath,
        setDraftSession,
        showFeedback,
    ]);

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
        const relativePath = node.path.replace(/^_flows\/?/, '');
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
    }, []);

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

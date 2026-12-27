import {
    useCallback,
    useEffect,
    useMemo,
    useRef,
    useState,
    type Dispatch,
    type SetStateAction,
} from 'react';
import { flushSync } from 'react-dom';
import type { Edge, Node } from '@xyflow/react';

import {
    commitOfflineCurrentFlow,
    getOfflineFlowCommitStatus,
    getOfflineFlowDocument,
    saveOfflineFlowDocument,
    type NodePosition,
    type OfflineFlowDocument,
    type OfflineFlowNode,
    type OfflineFlowNodeKind,
} from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../../utils/error';
import {
    addFlowNode,
    applyFlowCanvasEdges,
    applyFlowCanvasLayout,
    applyFlowCanvasNodes,
    flattenFlowDocumentNodes,
    renameFlowNode,
    type RenameFlowNodeFailureReason,
} from './flowDocumentMutations';
import { buildFlowDocumentSignature } from '../canvas/flowCanvasState';
import {
    buildRecoverySnapshotFromSession,
    createFlowDraftSession,
    forceOverwriteRebase,
    flushNodeEditorDraft,
    hasFlowDraftChanges,
    prepareSessionForLeave,
    rebaseFlowDraftSession,
    replaceFlowDraftWorkingDocument,
    resolveDraftConflict,
    type FlowDraftSession,
} from './flowDraftController';
import {
    findFirstNodeWithInvalidDataSource,
    validateSqlNodeDataSourceRequirement,
} from '../editor/nodeEditorDataSourceRules';
import { resolvePendingNodeEditorDraftAfterDocumentChange } from '../editor/pendingNodeEditorDraftState';
import {
    readRecoverySnapshot,
    removeRecoverySnapshot,
    writeRecoverySnapshot,
} from './recoverySnapshotStore';
import {
    buildSaveFlowDocumentRequest,
    findFirstNodeWithInvalidTransferEditorDraft,
    hasPendingNodeEditorDraftChanges,
    isSaveConflictError,
    prepareFlowSessionForSave,
    type PendingNodeOverrideForSave,
} from './flowSaveTransaction';
import { useNodeEditorDraftController } from '../editor/useNodeEditorDraftController';
import type { TransferConfig } from '../transfer/transferTypes';

const EMPTY_SELECTED_TASK_IDS: string[] = [];

function computePutPayloadSignature(groupId: number, session: FlowDraftSession): string | null {
    try {
        return JSON.stringify(
            buildSaveFlowDocumentRequest(groupId, session),
            (key, value: unknown) => (key === 'documentHash' || key === 'documentUpdatedAt' ? undefined : value),
        );
    } catch {
        return null;
    }
}

export interface UseFlowEditingSessionParams {
    groupId: number | null;
    loadScheduleSnapshot: (path: string) => Promise<void>;
    showFeedback: (payload: FeedbackPayload) => void;
    refreshRepoStatus: () => Promise<void>;
    resetExecutionAndSchedule?: () => void;
}

export interface OpenFlowDocumentOptions {
    preferRecoverySnapshot?: boolean;
    force?: boolean;
    canLeaveDirty?: boolean;
    skipLeaveCurrent?: boolean;
    canApply?: () => boolean;
    onSuperseded?: () => void;
}

export interface DraftRenameGuardSnapshot {
    session: FlowDraftSession | null;
    activeFlowPath: string | null;
    isSaving: boolean;
    hasSaveConflict: boolean;
    hasIncompleteTransferDraft: boolean;
    hasPendingDraftChanges: boolean;
    nodeEditorOpen: boolean;
    inFlightSavePromise: Promise<unknown> | null;
    savingCount: number;
}

interface SaveConflictState {
    path: string;
    pendingSession: FlowDraftSession;
}

function buildCanvasNodesFromFlowDocument(document: OfflineFlowDocument): Node[] {
    return flattenFlowDocumentNodes(document).map((node, index) => {
        const position = document.layout?.[node.taskId] ?? { x: 250, y: index * 120 };

        return {
            id: node.taskId,
            type: 'flowNode',
            position: { ...position },
            data: {},
        };
    });
}

function buildCanvasEdgesFromFlowDocument(document: OfflineFlowDocument): Edge[] {
    return (document.edges ?? []).map((edge) => ({
        id: `${edge.source}->${edge.target}`,
        source: edge.source,
        target: edge.target,
        type: 'default',
    }));
}

export function useFlowEditingSession(params: UseFlowEditingSessionParams) {
    const {
        groupId,
        loadScheduleSnapshot,
        showFeedback,
        refreshRepoStatus,
        resetExecutionAndSchedule,
    } = params;
    const [activeFlowPath, setActiveFlowPath] = useState<string | null>(null);
    const [flowLoading, setFlowLoading] = useState(false);
    const [draftSession, setDraftSession] = useState<FlowDraftSession | null>(null);
    const [savingFlow, setSavingFlow] = useState(false);
    const [flowCommitDirty, setFlowCommitDirty] = useState(false);
    const [flowAhead, setFlowAhead] = useState(false);
    const [saveConflictState, setSaveConflictState] = useState<SaveConflictState | null>(null);
    const [saveConflictPending, setSaveConflictPending] = useState(false);
    const [draftSaveState, setDraftSaveState] = useState<'idle' | 'saving' | 'saved' | 'error'>('idle');
    const [draftSavedAt, setDraftSavedAt] = useState<number | null>(null);
    const [draftSaveError, setDraftSaveError] = useState<string | null>(null);
    const [draftPersistencePaused, setDraftPersistencePausedState] = useState(false);
    const currentGroupIdRef = useRef<number | null>(groupId);
    const groupActionVersionRef = useRef(0);
    const draftSessionRef = useRef<FlowDraftSession | null>(null);
    const activeFlowPathRef = useRef<string | null>(null);
    const flowLoadSeqRef = useRef(0);
    const draftPersistencePausedRef = useRef(false);
    const savingFlowRef = useRef(false);
    const savingCountRef = useRef(0);
    const savingGroupTokenRef = useRef(0);
    const saveChainRef = useRef<Promise<unknown>>(Promise.resolve());
    const saveChainBusyRef = useRef(false);
    const lastCompletedPayloadSignatureRef = useRef<string | null>(null);
    const inFlightSavePromiseRef = useRef<Promise<unknown> | null>(null);
    const saveConflictStateRef = useRef<SaveConflictState | null>(null);
    saveConflictStateRef.current = saveConflictState;
    const canvasNodesRef = useRef<Node[]>([]);
    const canvasEdgesRef = useRef<Edge[]>([]);

    const setDraftSessionSync = useCallback((nextValue: SetStateAction<FlowDraftSession | null>) => {
        const nextSession = typeof nextValue === 'function'
            ? (nextValue as (current: FlowDraftSession | null) => FlowDraftSession | null)(draftSessionRef.current)
            : nextValue;
        draftSessionRef.current = nextSession;
        setDraftSession(nextSession);
        return nextSession;
    }, []);

    if (currentGroupIdRef.current !== groupId) {
        currentGroupIdRef.current = groupId;
        groupActionVersionRef.current += 1;
        savingGroupTokenRef.current += 1;
        savingCountRef.current = 0;
        saveChainBusyRef.current = false;
        saveChainRef.current = Promise.resolve();
        lastCompletedPayloadSignatureRef.current = null;
        inFlightSavePromiseRef.current = null;
    }

    useEffect(() => {
        draftPersistencePausedRef.current = false;
        setDraftPersistencePausedState(false);
        savingFlowRef.current = false;
        setSavingFlow(false);
    }, [groupId]);

    const flowDocument = draftSession?.workingDraft ?? null;
    const activeNodeId = draftSession?.selectedNodeId ?? null;
    const selectedTaskIds = draftSession?.selectedTaskIds ?? EMPTY_SELECTED_TASK_IDS;
    const staleDraft = draftSession?.conflict ?? null;
    const activeNode = useMemo(
        () => flattenFlowDocumentNodes(flowDocument).find((node) => node.taskId === activeNodeId) ?? null,
        [activeNodeId, flowDocument],
    );
    const nodeCount = useMemo(() => flattenFlowDocumentNodes(flowDocument).length, [flowDocument]);
    const workingDraftSignature = useMemo(
        () => (draftSession ? buildFlowDocumentSignature(draftSession.workingDraft) : null),
        [draftSession?.workingDraft],
    );
    const baseDraftSignature = useMemo(
        () => (draftSession ? buildFlowDocumentSignature(draftSession.baseDocument) : null),
        [draftSession?.baseDocument],
    );
    const isDirty = draftSession !== null && workingDraftSignature !== baseDraftSignature;

    useEffect(() => {
        draftSessionRef.current = draftSession;
    }, [draftSession]);

    useEffect(() => {
        activeFlowPathRef.current = activeFlowPath;
    }, [activeFlowPath]);

    const captureGroupActionGuard = useCallback((expectedGroupId: number | null) => {
        const version = groupActionVersionRef.current;
        return () => currentGroupIdRef.current === expectedGroupId && groupActionVersionRef.current === version;
    }, []);

    const setSelectedNodeId = useCallback((nextSelectedNodeId: string | null) => {
        setDraftSessionSync((current) => current ? { ...current, selectedNodeId: nextSelectedNodeId } : current);
    }, [setDraftSessionSync]);

    const setSelectedTaskIds = useCallback((nextValue: string[] | ((current: string[]) => string[])) => {
        setDraftSessionSync((current) => {
            if (!current) return current;
            const nextSelectedTaskIds = typeof nextValue === 'function' ? nextValue(current.selectedTaskIds) : nextValue;
            return {
                ...current,
                selectedTaskIds: [...nextSelectedTaskIds],
            };
        });
    }, [setDraftSessionSync]);

    const {
        nodeEditorOpen,
        nodeEditorContent,
        pendingNodeEditorDraftRef,
        openNodeEditor: openNodeEditorFromController,
        setNodeEditorOpen,
        updateNodeEditorContent,
        stageNodeEditorDraft: stageNodeEditorDraftFromController,
        saveNodeEditorDraft,
        resetNodeEditorState,
        cancelNodeEditorDraftFlush,
        clearPendingNodeEditorDraft,
    } = useNodeEditorDraftController({
        flowDocument,
        activeNodeId,
        setSelectedNodeId,
        setDraftSessionSync,
    });

    const openNodeEditor = useCallback((taskId: string) => {
        if (draftPersistencePausedRef.current) return;
        openNodeEditorFromController(taskId);
    }, [openNodeEditorFromController]);

    const stageNodeEditorDraft = useCallback((
        content: string,
        dataSourceId?: number,
        dataSourceType?: string,
        transfer?: TransferConfig,
        transferDraft?: TransferConfig,
        transferDraftValid?: boolean,
        hiveConf?: Record<string, string>,
    ) => {
        if (draftPersistencePausedRef.current) return null;
        return stageNodeEditorDraftFromController(
            content,
            dataSourceId,
            dataSourceType,
            transfer,
            transferDraft,
            transferDraftValid,
            hiveConf,
        );
    }, [stageNodeEditorDraftFromController]);

    const nodeEditorOpenRef = useRef(nodeEditorOpen);
    nodeEditorOpenRef.current = nodeEditorOpen;

    const syncCanvasRefsFromDocument = useCallback((document: OfflineFlowDocument) => {
        canvasNodesRef.current = buildCanvasNodesFromFlowDocument(document);
        canvasEdgesRef.current = buildCanvasEdgesFromFlowDocument(document);
    }, []);

    const applyFlowDocumentPayload = useCallback((
        path: string,
        payload: OfflineFlowDocument,
        options?: { preferRecoverySnapshot?: boolean },
    ) => {
        const preferRecovery = options?.preferRecoverySnapshot ?? true;
        if (!preferRecovery) {
            cancelNodeEditorDraftFlush();
            resetNodeEditorState();
            if (groupId) {
                removeRecoverySnapshot(groupId, path);
            }
            setSaveConflictState((current) => (current && current.path === path ? null : current));
        }
        const snapshot = groupId && preferRecovery
            ? readRecoverySnapshot(groupId, path)
            : null;
        const nextSession = createFlowDraftSession({
            path,
            serverDocument: payload,
            snapshot,
        });
        clearPendingNodeEditorDraft();
        syncCanvasRefsFromDocument(nextSession.workingDraft);
        setActiveFlowPath(path);
        setDraftSessionSync(nextSession);
        setDraftSaveState('idle');
        setDraftSavedAt(null);
        setDraftSaveError(null);
    }, [
        cancelNodeEditorDraftFlush,
        clearPendingNodeEditorDraft,
        groupId,
        resetNodeEditorState,
        setDraftSessionSync,
        syncCanvasRefsFromDocument,
    ]);

    const leaveCurrentFlow = useCallback((
        session?: FlowDraftSession | null,
        groupOverride: number | null = groupId,
    ) => {
        const sessionToLeave = session === undefined ? draftSessionRef.current : session;
        if (!groupOverride || !sessionToLeave) return null;
        cancelNodeEditorDraftFlush();
        const result = prepareSessionForLeave(sessionToLeave, pendingNodeEditorDraftRef.current, Date.now());
        setDraftSessionSync(result.nextSession);
        clearPendingNodeEditorDraft();
        if (result.snapshot) {
            writeRecoverySnapshot(groupOverride, sessionToLeave.path, result.snapshot);
        } else if (sessionToLeave.conflict) {
            writeRecoverySnapshot(groupOverride, sessionToLeave.path, sessionToLeave.conflict.snapshot);
        } else {
            removeRecoverySnapshot(groupOverride, sessionToLeave.path);
        }
        return result;
    }, [cancelNodeEditorDraftFlush, clearPendingNodeEditorDraft, groupId, pendingNodeEditorDraftRef, setDraftSessionSync]);

    const discardCurrentFlowDraft = useCallback((groupOverride: number | null = groupId) => {
        const sessionToDiscard = draftSessionRef.current;
        if (!groupOverride || !sessionToDiscard) return null;
        cancelNodeEditorDraftFlush();
        const result = prepareSessionForLeave(sessionToDiscard, pendingNodeEditorDraftRef.current, Date.now());
        setDraftSessionSync(result.nextSession);
        clearPendingNodeEditorDraft();
        removeRecoverySnapshot(groupOverride, sessionToDiscard.path);
        return result;
    }, [cancelNodeEditorDraftFlush, clearPendingNodeEditorDraft, groupId, pendingNodeEditorDraftRef, setDraftSessionSync]);

    const openFlowDocument = useCallback(async (pathValue: string, options?: OpenFlowDocumentOptions) => {
        if (!groupId) return false;
        const normalizedPath = pathValue.trim();
        if (!normalizedPath) {
            return false;
        }

        // 纯同步前置拒绝判断必须在分配 flowLoadSeq 与改 loading/会话之前完成
        const currentSession = draftSessionRef.current;
        const isSwitchingPath = Boolean(currentSession && currentSession.path !== normalizedPath);
        const isSwitchingFlow = Boolean(isSwitchingPath && !options?.skipLeaveCurrent);
        if (isSwitchingFlow && currentSession && !options?.force && !options?.canLeaveDirty && hasFlowDraftChanges(currentSession)) {
            return false;
        }

        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        const loadSeq = ++flowLoadSeqRef.current;
        let didApplyFlowDocument = false;

        if (isSwitchingFlow && currentSession) {
            leaveCurrentFlow(currentSession);
        }

        setFlowLoading(true);
        try {
            const payload = await getOfflineFlowDocument(groupId, normalizedPath);
            if (!isCurrentGroupAction()) return false;
            if (loadSeq !== flowLoadSeqRef.current) {
                options?.onSuperseded?.();
                return false;
            }
            if (options?.canApply && !options.canApply()) return false;
            applyFlowDocumentPayload(normalizedPath, payload, options);
            lastCompletedPayloadSignatureRef.current = null;
            didApplyFlowDocument = true;
            if (isSwitchingPath) {
                resetExecutionAndSchedule?.();
            }
            void Promise.resolve(loadScheduleSnapshot(normalizedPath)).catch(() => undefined);
            return true;
        } catch (error) {
            if (!isCurrentGroupAction()) return false;
            if (loadSeq !== flowLoadSeqRef.current) {
                options?.onSuperseded?.();
                return false;
            }
            if (options?.canApply && !options.canApply()) return false;
            if (didApplyFlowDocument) {
                return true;
            }
            showFeedback({
                tone: 'error',
                title: '任务打开失败',
                detail: getErrorMessage(error, ''),
            });
            return false;
        } finally {
            if (isCurrentGroupAction() && loadSeq === flowLoadSeqRef.current) {
                setFlowLoading(false);
            }
        }
    }, [
        applyFlowDocumentPayload,
        captureGroupActionGuard,
        groupId,
        leaveCurrentFlow,
        loadScheduleSnapshot,
        resetExecutionAndSchedule,
        showFeedback,
    ]);

    const resetAfterBranchSwitch = useCallback(() => {
        flowLoadSeqRef.current += 1;
        canvasNodesRef.current = [];
        canvasEdgesRef.current = [];
        setActiveFlowPath(null);
        setFlowLoading(false);
        setDraftSessionSync(null);
        resetNodeEditorState();
        draftPersistencePausedRef.current = false;
        setDraftPersistencePausedState(false);
        savingGroupTokenRef.current += 1;
        savingCountRef.current = 0;
        saveChainBusyRef.current = false;
        saveChainRef.current = Promise.resolve();
        lastCompletedPayloadSignatureRef.current = null;
        inFlightSavePromiseRef.current = null;
        savingFlowRef.current = false;
        setSavingFlow(false);
        setFlowCommitDirty(false);
        setFlowAhead(false);
        setSaveConflictState(null);
        setSaveConflictPending(false);
        setDraftSaveState('idle');
        setDraftSavedAt(null);
        setDraftSaveError(null);
        resetExecutionAndSchedule?.();
    }, [
        resetExecutionAndSchedule,
        resetNodeEditorState,
        setDraftSessionSync,
    ]);

    const refreshCurrentFlowCommitStatus = useCallback(async () => {
        if (!groupId || !activeFlowPath) {
            setFlowCommitDirty(false);
            setFlowAhead(false);
            return;
        }
        const requestedGroupId = groupId;
        const requestedFlowPath = activeFlowPath;
        try {
            const result = await getOfflineFlowCommitStatus(requestedGroupId, requestedFlowPath);
            if (
                result.groupId === requestedGroupId
                && requestedGroupId === currentGroupIdRef.current
                && result.flowPath === activeFlowPathRef.current
            ) {
                setFlowCommitDirty(result.dirty);
                setFlowAhead(Boolean(result.ahead));
            }
        } catch {
            if (requestedGroupId === currentGroupIdRef.current && requestedFlowPath === activeFlowPathRef.current) {
                setFlowCommitDirty(false);
                setFlowAhead(false);
            }
        }
    }, [activeFlowPath, groupId]);

    useEffect(() => {
        void refreshCurrentFlowCommitStatus();
    }, [refreshCurrentFlowCommitStatus]);

    const renameNode = useCallback((oldId: string, newId: string) => {
        let failureReason: RenameFlowNodeFailureReason | null = null;
        let nextDocument: OfflineFlowDocument | null = null;
        flushSync(() => {
            setDraftSessionSync((current) => {
                if (!current) return current;
                const result = renameFlowNode({
                    document: current.workingDraft,
                    oldId,
                    newId,
                    activeNodeId: current.selectedNodeId,
                    selectedTaskIds: current.selectedTaskIds,
                });
                if (!result.ok) {
                    failureReason = result.reason;
                    return current;
                }

                nextDocument = result.document;
                return {
                    ...replaceFlowDraftWorkingDocument(current, result.document),
                    selectedNodeId: result.nextActiveNodeId,
                    selectedTaskIds: result.nextSelectedTaskIds,
                };
            });
        });
        if (nextDocument) {
            syncCanvasRefsFromDocument(nextDocument);
        }

        if (failureReason === 'duplicate') {
            showFeedback({ tone: 'error', title: '重命名失败', detail: '节点名称已存在' });
        } else if (failureReason === 'invalid-format') {
            showFeedback({ tone: 'error', title: '重命名失败', detail: '仅支持字母、数字和下划线' });
        }
    }, [setDraftSessionSync, showFeedback, syncCanvasRefsFromDocument]);

    const addNode = useCallback((kind: OfflineFlowNodeKind, position: NodePosition) => {
        let failureReason: 'max-nodes' | null = null;
        let nextDocument: OfflineFlowDocument | null = null;
        flushSync(() => {
            setDraftSessionSync((current) => {
                if (!current) return current;
                const result = addFlowNode({
                    document: current.workingDraft,
                    kind,
                    position,
                    selectedTaskIds: current.selectedTaskIds,
                    maxNodes: 20,
                });
                if (!result.ok) {
                    failureReason = result.reason;
                    return current;
                }

                nextDocument = result.document;
                return {
                    ...replaceFlowDraftWorkingDocument(current, result.document),
                    selectedNodeId: result.nextActiveNodeId,
                    selectedTaskIds: result.nextSelectedTaskIds,
                };
            });
        });
        if (nextDocument) {
            syncCanvasRefsFromDocument(nextDocument);
        }

        if (failureReason === 'max-nodes') {
            showFeedback({ tone: 'info', title: '节点数量已达上限', detail: '单任务最多支持 20 个节点' });
        }
    }, [setDraftSessionSync, showFeedback, syncCanvasRefsFromDocument]);

    const updateCanvasNodes = useCallback((nodes: Node[]) => {
        if (draftPersistencePausedRef.current) return;
        const previousNodeIds = new Set(canvasNodesRef.current.map((node) => node.id));
        const nextNodeIds = new Set(nodes.map((node) => node.id));
        canvasNodesRef.current = nodes;
        const nodeSetChanged = previousNodeIds.size !== nextNodeIds.size
            || Array.from(previousNodeIds).some((nodeId) => !nextNodeIds.has(nodeId));
        if (!nodeSetChanged) {
            return;
        }

        const pendingDraft = pendingNodeEditorDraftRef.current;
        let nextPendingDraft = pendingDraft;
        let nextCanvasDocument: OfflineFlowDocument | null = null;
        const shouldResetNodeEditor = Boolean(pendingDraft && !nextNodeIds.has(pendingDraft.taskId));

        setDraftSessionSync((current) => {
            if (!current) {
                nextPendingDraft = null;
                return current;
            }

            const currentWithPending = pendingDraft
                ? flushNodeEditorDraft(current, pendingDraft)
                : current;
            const canvasResult = applyFlowCanvasNodes({
                document: currentWithPending.workingDraft,
                nodes,
                edges: canvasEdgesRef.current,
                activeNodeId: currentWithPending.selectedNodeId,
                selectedTaskIds: currentWithPending.selectedTaskIds,
            });
            const nextDocument = canvasResult.document;
            nextCanvasDocument = nextDocument;
            nextPendingDraft = resolvePendingNodeEditorDraftAfterDocumentChange(pendingDraft, nextDocument);

            return {
                ...replaceFlowDraftWorkingDocument(currentWithPending, nextDocument),
                selectedNodeId: canvasResult.nextActiveNodeId,
                selectedTaskIds: [...canvasResult.nextSelectedTaskIds],
            };
        });

        pendingNodeEditorDraftRef.current = nextPendingDraft;
        if (nextCanvasDocument) {
            canvasEdgesRef.current = buildCanvasEdgesFromFlowDocument(nextCanvasDocument);
        }
        if (shouldResetNodeEditor) {
            resetNodeEditorState();
        }
    }, [pendingNodeEditorDraftRef, resetNodeEditorState, setDraftSessionSync]);

    const updateCanvasEdges = useCallback((edges: Edge[]) => {
        if (draftPersistencePausedRef.current) return;
        canvasEdgesRef.current = edges;
        let nextCanvasDocument: OfflineFlowDocument | null = null;
        setDraftSessionSync((current) => {
            if (!current) return current;
            const nextDocument = applyFlowCanvasEdges(current.workingDraft, edges);
            if (JSON.stringify(current.workingDraft.edges) === JSON.stringify(nextDocument.edges)) {
                return current;
            }
            nextCanvasDocument = nextDocument;
            return replaceFlowDraftWorkingDocument(current, nextDocument);
        });
        if (nextCanvasDocument) {
            canvasEdgesRef.current = buildCanvasEdgesFromFlowDocument(nextCanvasDocument);
        }
    }, [setDraftSessionSync]);

    const commitCanvasLayout = useCallback((nodes: Node[]) => {
        if (draftPersistencePausedRef.current) return;
        canvasNodesRef.current = nodes;
        let nextCanvasDocument: OfflineFlowDocument | null = null;
        setDraftSessionSync((current) => {
            if (!current) return current;
            const nextDocument = applyFlowCanvasLayout(current.workingDraft, nodes);
            if (JSON.stringify(current.workingDraft.layout) === JSON.stringify(nextDocument.layout)) {
                return current;
            }
            nextCanvasDocument = nextDocument;
            return replaceFlowDraftWorkingDocument(current, nextDocument);
        });
        if (nextCanvasDocument) {
            canvasNodesRef.current = buildCanvasNodesFromFlowDocument(nextCanvasDocument);
        }
    }, [setDraftSessionSync]);

    const prepareCurrentSessionForSave = useCallback((nodeOverride?: PendingNodeOverrideForSave) => {
        cancelNodeEditorDraftFlush();
        const currentSession = draftSessionRef.current;
        const pendingDraft = pendingNodeEditorDraftRef.current;
        if (!currentSession) {
            clearPendingNodeEditorDraft();
            return null;
        }

        const prepared = prepareFlowSessionForSave({
            session: currentSession,
            pendingDraft,
            nodeOverride,
        });
        clearPendingNodeEditorDraft();
        if (pendingDraft) {
            setDraftSessionSync(prepared.sessionAfterPendingDraft);
        }
        return prepared;
    }, [cancelNodeEditorDraftFlush, clearPendingNodeEditorDraft, pendingNodeEditorDraftRef, setDraftSessionSync]);

    const validateDocumentForAction = useCallback((documentForAction?: FlowDraftSession['workingDraft'], nodeOverride?: PendingNodeOverrideForSave) => {
        const currentDocument = documentForAction ?? draftSessionRef.current?.workingDraft ?? null;
        if (!currentDocument) return true;

        const invalidTransferDraftNode = findFirstNodeWithInvalidTransferEditorDraft(currentDocument, nodeOverride);
        if (invalidTransferDraftNode) {
            showFeedback({
                tone: 'error',
                title: 'Transfer 配置未完成',
                detail: `请完善节点「${invalidTransferDraftNode.taskId}」的配置`,
            });
            return false;
        }

        const invalidNode = findFirstNodeWithInvalidDataSource(currentDocument, nodeOverride);
        if (invalidNode) {
            const validation = validateSqlNodeDataSourceRequirement({
                kind: invalidNode.kind,
                dataSourceId: invalidNode.dataSourceId,
                dataSourceType: invalidNode.dataSourceType,
                strict: true,
                taskId: invalidNode.taskId,
            });
            if (!validation.allowed && validation.feedback) {
                showFeedback(validation.feedback);
                return false;
            }
        }
        return true;
    }, [showFeedback]);

    const persistFlowSession = useCallback(async (sessionForSave: FlowDraftSession) => {
        if (!groupId) {
            throw new Error('Missing groupId');
        }
        return saveOfflineFlowDocument(buildSaveFlowDocumentRequest(groupId, sessionForSave));
    }, [groupId]);

    // 草稿持久化（自动保存与强制 flush 共用）：不做图校验与动作校验，草稿允许中间态；
    // 校验只发生在提交（commitCurrentFlow）与执行前。
    const persistDraftNow = useCallback(async (
        targetGroupId: number,
        options?: { refreshRepo?: boolean; nodeOverride?: PendingNodeOverrideForSave },
        skipIfClean = false,
    ): Promise<boolean> => {
        // 排队等待前一个保存的任务，轮到执行时基于最新 ref 重算 dirty，已被前一笔保存干净的不再发重复 PUT
        if (draftPersistencePausedRef.current || currentGroupIdRef.current !== targetGroupId) return false;
        if (skipIfClean) {
            const latest = draftSessionRef.current;
            const hasUnsavedNow = latest ? hasFlowDraftChanges(latest) : false;
            const pendingUnsaved = hasPendingNodeEditorDraftChanges(latest, pendingNodeEditorDraftRef.current);
            if (!options?.nodeOverride && !hasUnsavedNow && !pendingUnsaved) return true;
        }
        const prepared = prepareCurrentSessionForSave(options?.nodeOverride);
        if (!prepared) return false;
        const sessionForSave = prepared.sessionForSave;
        const savingFlowPath = sessionForSave.path;
        const isCurrentGroupAction = captureGroupActionGuard(targetGroupId);

        setDraftSaveState('saving');
        const sentPayloadSignature = computePutPayloadSignature(targetGroupId, sessionForSave);
        try {
            setDraftSessionSync(sessionForSave);

            const response = await persistFlowSession(sessionForSave);
            if (!isCurrentGroupAction() || currentGroupIdRef.current !== targetGroupId) return false;
            lastCompletedPayloadSignatureRef.current = sentPayloadSignature;

            // 用 rebase 时刻的最新 ref 合并：保留本地未落盘 transferDraft 与 PUT 期间的新修改，基线始终是服务端文档
            let rebasedSession: FlowDraftSession | null = null;
            setDraftSessionSync((current) => {
                if (!current || current.path !== savingFlowPath || current.baseDocument.groupId !== targetGroupId) {
                    return current;
                }
                const nextSession = rebaseFlowDraftSession(sessionForSave, response, { latestSession: current });
                rebasedSession = nextSession;
                return nextSession;
            });

            const pendingNow = pendingNodeEditorDraftRef.current;
            if (rebasedSession && pendingNow && hasPendingNodeEditorDraftChanges(rebasedSession, pendingNow)) {
                const mergedWithPending = flushNodeEditorDraft(rebasedSession, pendingNow);
                rebasedSession = mergedWithPending;
                setDraftSessionSync(mergedWithPending);
            }

            if (activeFlowPathRef.current === savingFlowPath) {
                if (
                    rebasedSession
                    && (hasFlowDraftChanges(rebasedSession)
                        || hasPendingNodeEditorDraftChanges(rebasedSession, pendingNodeEditorDraftRef.current))
                ) {
                    writeRecoverySnapshot(
                        targetGroupId,
                        savingFlowPath,
                        buildRecoverySnapshotFromSession(rebasedSession, Date.now()),
                    );
                } else {
                    removeRecoverySnapshot(targetGroupId, savingFlowPath);
                }
                await Promise.all([
                    refreshCurrentFlowCommitStatus(),
                    options?.refreshRepo ? refreshRepoStatus() : Promise.resolve(),
                ]);
                if (isCurrentGroupAction() && activeFlowPathRef.current === savingFlowPath) {
                    setDraftSaveState('saved');
                    setDraftSavedAt(Date.now());
                    setDraftSaveError(null);
                }
            }
            return true;
        } catch (error) {
            if (!isCurrentGroupAction()) return false;

            if (isSaveConflictError(error)) {
                writeRecoverySnapshot(targetGroupId, sessionForSave.path, buildRecoverySnapshotFromSession(sessionForSave, Date.now()));
                if (activeFlowPathRef.current === savingFlowPath) {
                    setSaveConflictState({
                        path: sessionForSave.path,
                        pendingSession: sessionForSave,
                    });
                    // 冲突弹窗期间暂停自动保存，待用户裁决后恢复
                    setDraftSaveState('idle');
                }
                return false;
            }
            if (activeFlowPathRef.current === savingFlowPath) {
                setDraftSaveState('error');
                setDraftSaveError(getErrorMessage(error, ''));
            }
            return false;
        }
    }, [
        captureGroupActionGuard,
        pendingNodeEditorDraftRef,
        persistFlowSession,
        prepareCurrentSessionForSave,
        refreshCurrentFlowCommitStatus,
        refreshRepoStatus,
        setDraftSessionSync,
    ]);

    const persistDraft = useCallback((options?: { refreshRepo?: boolean; nodeOverride?: PendingNodeOverrideForSave }): Promise<boolean> => {
        if (draftPersistencePausedRef.current) return Promise.resolve(false);
        if (!groupId || !activeFlowPath) return Promise.resolve(false);

        const targetGroupId = groupId;
        const token = savingGroupTokenRef.current;
        // 计数覆盖排队中 + 执行中的全部保存任务：前一笔完成但后续未 settle 时 isSaving 仍为 true
        savingCountRef.current += 1;
        savingFlowRef.current = true;
        setSavingFlow(true);
        setDraftSaveState('saving');

        const runNext = async (skipIfClean: boolean): Promise<boolean> => {
            if (savingGroupTokenRef.current !== token || draftPersistencePausedRef.current) return false;
            return persistDraftNow(targetGroupId, options, skipIfClean);
        };
        let task: Promise<boolean>;
        if (!saveChainBusyRef.current) {
            // 空闲时立即同步启动（保持显式保存的既有调用时序，首个 PUT 同步发出）
            saveChainBusyRef.current = true;
            task = runNext(false);
        } else {
            task = saveChainRef.current.then(() => runNext(true));
        }
        const wrapped = task.catch((error: unknown) => {
            if (savingGroupTokenRef.current === token) {
                setDraftSaveState('error');
                setDraftSaveError(getErrorMessage(error, ''));
            }
            return false;
        }).finally(() => {
            if (savingGroupTokenRef.current === token) {
                savingCountRef.current = Math.max(0, savingCountRef.current - 1);
                if (savingCountRef.current === 0) {
                    saveChainBusyRef.current = false;
                    saveChainRef.current = Promise.resolve();
                    inFlightSavePromiseRef.current = null;
                    savingFlowRef.current = false;
                    setSavingFlow(false);
                }
            }
        });
        saveChainRef.current = wrapped.then(() => undefined, () => undefined);
        inFlightSavePromiseRef.current = saveChainRef.current;
        return wrapped;
    }, [activeFlowPath, groupId, persistDraftNow]);

    const flushDraftNow = useCallback(async (): Promise<boolean> => persistDraft(), [persistDraft]);

    const flushPendingDraftIfDirty = useCallback(async (): Promise<boolean> => {
        const currentSession = draftSessionRef.current;
        const pendingDraft = pendingNodeEditorDraftRef.current;
        const dirtyNow = currentSession !== null && hasFlowDraftChanges(currentSession);
        const pendingDraftChanged = hasPendingNodeEditorDraftChanges(currentSession, pendingDraft);
        if (!dirtyNow && !pendingDraftChanged) {
            return true;
        }
        return persistDraft();
    }, [pendingNodeEditorDraftRef, persistDraft]);

    const setDraftPersistencePaused = useCallback((paused: boolean) => {
        draftPersistencePausedRef.current = paused;
        setDraftPersistencePausedState(paused);
    }, []);

    const getDraftRenameSnapshot = useCallback((): DraftRenameGuardSnapshot => {
        const session = draftSessionRef.current;
        const pendingDraft = pendingNodeEditorDraftRef.current;
        const nodeOverride = pendingDraft ? {
            taskId: pendingDraft.taskId,
            content: pendingDraft.scriptContent,
            dataSourceId: pendingDraft.dataSourceId,
            dataSourceType: pendingDraft.dataSourceType,
            transfer: pendingDraft.transfer,
            transferDraft: pendingDraft.transferDraft,
            transferDraftValid: pendingDraft.transferDraftValid,
            hiveConf: pendingDraft.hiveConf,
        } : undefined;
        return {
            session,
            activeFlowPath: draftSessionRef.current?.path ?? activeFlowPathRef.current,
            isSaving: savingFlowRef.current,
            hasSaveConflict: saveConflictStateRef.current !== null,
            hasIncompleteTransferDraft: Boolean(
                session && findFirstNodeWithInvalidTransferEditorDraft(session.workingDraft, nodeOverride),
            ),
            hasPendingDraftChanges: hasPendingNodeEditorDraftChanges(session, pendingDraft),
            nodeEditorOpen: nodeEditorOpenRef.current,
            inFlightSavePromise: inFlightSavePromiseRef.current,
            savingCount: savingCountRef.current,
        };
    }, [pendingNodeEditorDraftRef]);

    // 自动保存：工作草稿内容变化后防抖 2s 静默持久化。
    // 节点编辑器打开时不自动保存（避免打字中 flush 打断输入）；保存冲突未裁决前暂停；
    // 最近一次 PUT 已成功发送过相同载荷但本地仍保留未落盘 transferDraft 时，不再每 2s 空转重发。
    const draftDirtyNow = isDirty;
    const persistableSignature = draftSession && groupId
        ? computePutPayloadSignature(groupId, draftSession)
        : null;
    useEffect(() => {
        if (!draftDirtyNow || saveConflictState || nodeEditorOpen || draftPersistencePaused) {
            return;
        }
        if (persistableSignature !== null && persistableSignature === lastCompletedPayloadSignatureRef.current) {
            return;
        }
        const timer = setTimeout(() => {
            void persistDraft();
        }, 2000);
        return () => clearTimeout(timer);
    }, [draftDirtyNow, persistableSignature, workingDraftSignature, saveConflictState, nodeEditorOpen, draftPersistencePaused, persistDraft]);

    const commitCurrentFlow = useCallback(async (
        message: string,
        mode: 'save-and-commit' | 'saved-only',
    ) => {
        if (!groupId || !activeFlowPath) return false;
        try {
            const currentSession = draftSessionRef.current;
            const pendingDraft = pendingNodeEditorDraftRef.current;
            const pendingDraftChanged = hasPendingNodeEditorDraftChanges(currentSession, pendingDraft);
            // 提交前校验数据源/Transfer 完整性（不校验连通性）
            if (!validateDocumentForAction()) {
                return false;
            }
            if (
                mode === 'save-and-commit'
                && currentSession
                && (hasFlowDraftChanges(currentSession) || pendingDraftChanged)
            ) {
                const saved = await persistDraft({ refreshRepo: false });
                if (!saved) return false;
            }
            const result = await commitOfflineCurrentFlow(groupId, activeFlowPath, message);
            if (result.success) {
                await Promise.all([refreshRepoStatus(), refreshCurrentFlowCommitStatus()]);
                showFeedback({ tone: 'success', title: result.message, detail: '' });
            }
            return result.success;
        } catch (error) {
            showFeedback({ tone: 'error', title: '当前任务提交失败', detail: getErrorMessage(error, '') });
            return false;
        }
    }, [
        activeFlowPath,
        groupId,
        pendingNodeEditorDraftRef,
        persistDraft,
        refreshCurrentFlowCommitStatus,
        refreshRepoStatus,
        showFeedback,
        validateDocumentForAction,
    ]);

    const restoreStaleDraft = useCallback(() => {
        if (!draftSessionRef.current?.conflict) return;
        setDraftSessionSync((current) => current ? resolveDraftConflict(current, 'restore-local') : current);
        showFeedback({
            tone: 'info',
            title: '已恢复旧草稿',
            detail: '',
        });
    }, [setDraftSessionSync, showFeedback]);

    const discardStaleDraft = useCallback(() => {
        if (!groupId || !activeFlowPath) return;
        removeRecoverySnapshot(groupId, activeFlowPath);
        setDraftSessionSync((current) => current ? resolveDraftConflict(current, 'load-server') : current);
        showFeedback({
            tone: 'info',
            title: '已丢弃本地草稿',
            detail: '',
        });
    }, [activeFlowPath, groupId, setDraftSessionSync, showFeedback]);

    const closeSaveConflict = useCallback(() => {
        if (saveConflictPending) return;
        setSaveConflictState(null);
    }, [saveConflictPending]);

    const discardSaveConflict = useCallback(async () => {
        if (!groupId || !saveConflictState) return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        setSaveConflictPending(true);
        try {
            const reloaded = await openFlowDocument(saveConflictState.path, { preferRecoverySnapshot: false });
            if (!isCurrentGroupAction()) return;
            if (!reloaded) return;
            removeRecoverySnapshot(groupId, saveConflictState.path);
            setSaveConflictState(null);
        } finally {
            if (isCurrentGroupAction()) {
                setSaveConflictPending(false);
            }
        }
    }, [captureGroupActionGuard, groupId, openFlowDocument, saveConflictState]);

    const overwriteSaveConflict = useCallback(async () => {
        if (!groupId || !saveConflictState) return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        setSaveConflictPending(true);
        try {
            const latest = await getOfflineFlowDocument(groupId, saveConflictState.path);
            if (!isCurrentGroupAction()) return;
            const rebasedSession = forceOverwriteRebase(saveConflictState.pendingSession, latest);
            writeRecoverySnapshot(groupId, rebasedSession.path, buildRecoverySnapshotFromSession(rebasedSession, Date.now()));
            setSaveConflictState({
                path: rebasedSession.path,
                pendingSession: rebasedSession,
            });
            setDraftSessionSync(rebasedSession);
            const response = await persistFlowSession(rebasedSession);
            if (!isCurrentGroupAction()) return;
            setDraftSessionSync(rebaseFlowDraftSession(rebasedSession, response));
            removeRecoverySnapshot(groupId, rebasedSession.path);
            setSaveConflictState(null);
            await Promise.all([refreshRepoStatus(), refreshCurrentFlowCommitStatus()]);
            if (!isCurrentGroupAction()) return;
            showFeedback({
                tone: 'success',
                title: '任务已保存',
                detail: '',
            });
        } catch (error) {
            if (!isCurrentGroupAction()) return;
            const detail = isSaveConflictError(error)
                ? '服务器版本再次变化，请确认后重试'
                : getErrorMessage(error, '');
            showFeedback({
                tone: 'error',
                title: '覆盖保存失败',
                detail,
            });
        } finally {
            if (isCurrentGroupAction()) {
                setSaveConflictPending(false);
            }
        }
    }, [
        captureGroupActionGuard,
        groupId,
        persistFlowSession,
        refreshCurrentFlowCommitStatus,
        refreshRepoStatus,
        saveConflictState,
        setDraftSessionSync,
        showFeedback,
    ]);

    return {
        activeFlowPath,
        setActiveFlowPath,
        flowLoading,
        draftSession,
        setDraftSession: setDraftSessionSync as Dispatch<SetStateAction<FlowDraftSession | null>>,
        nodeEditorOpen,
        nodeEditorContent,
        savingFlow,
        draftPersistencePaused,
        flowCommitDirty,
        flowAhead,
        saveConflictState,
        isSaveConflictPending: saveConflictPending,
        flowDocument,
        activeNodeId,
        selectedTaskIds,
        staleDraft,
        activeNode: activeNode as OfflineFlowNode | null,
        nodeCount,
        isDirty,
        draftSaveState,
        draftSavedAt,
        draftSaveError,
        canvasNodesRef,
        canvasEdgesRef,
        setSelectedNodeId,
        setSelectedTaskIds,
        applyFlowDocumentPayload,
        leaveCurrentFlow,
        discardCurrentFlowDraft,
        openFlowDocument,
        resetAfterBranchSwitch,
        openNodeEditor,
        setNodeEditorOpen,
        updateNodeEditorContent,
        stageNodeEditorDraft,
        saveNodeEditorDraft,
        resetNodeEditorState,
        cancelNodeEditorDraftFlush,
        renameNode,
        addNode,
        updateCanvasNodes,
        updateCanvasEdges,
        commitCanvasLayout,
        persistDraft,
        flushDraftNow,
        flushPendingDraftIfDirty,
        getDraftRenameSnapshot,
        setDraftPersistencePaused,
        validateDocumentForAction,
        commitCurrentFlow,
        closeSaveConflict,
        discardSaveConflict,
        overwriteSaveConflict,
        restoreStaleDraft,
        discardStaleDraft,
        refreshFlowCommitStatus: refreshCurrentFlowCommitStatus,
    };
}

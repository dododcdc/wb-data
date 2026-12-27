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
import { getActiveOfflineBranchForRequest } from '../../../utils/offlineBranchStore';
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
    sameFlowBusinessContent,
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
    type RecoverySnapshot,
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

function computePutPayloadSignature(groupId: number, session: Pick<FlowDraftSession, 'path' | 'workingDraft' | 'baseDocument'>): string | null {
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
    showFeedback: (payload: FeedbackPayload, durationMs?: number) => void;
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
    branch?: string;
    rename?: { base: OfflineFlowDocument; candidate: RecoverySnapshot | null };
}

type SaveOutcome = 'saved' | 'conflict' | 'failed' | 'cancelled';
interface SaveTask {
    readonly taskId: number;
    readonly epoch: number;
    readonly groupId: number;
    readonly branch: string;
    readonly path: string;
}
interface SaveOptions {
    refreshRepo?: boolean;
    nodeOverride?: PendingNodeOverrideForSave;
    overwrite?: boolean;
}

export interface DraftRenameGuardSnapshot {
    session: FlowDraftSession | null;
    activeFlowPath: string | null;
    isSaving: boolean;
    hasSaveConflict: boolean;
    nodeEditorOpen: boolean;
    inFlightSavePromise: Promise<SaveOutcome> | null;
    epoch?: number;
    scope?: object;
    branch?: string;
    markMovedAway?: () => void;
    savingCount: number;
}

interface SaveConflictState {
    path: string;
    deferred?: boolean;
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
    const currentGroupIdRef = useRef(groupId);
    const sessionEpochRef = useRef(1);
    const scopeRef = useRef({});
    const sessionBranchRef = useRef('main');
    const draftSessionRef = useRef<FlowDraftSession | null>(null);
    const flowLoadSeqRef = useRef(0);
    const draftPersistencePausedRef = useRef(false);
    const movedAwayPathsRef = useRef(new Set<string>());
    const saveTaskSeqRef = useRef(0);
    const inFlightCountByEpochRef = useRef(new Map<number, number>());
    const inFlightSavePromiseRef = useRef<Promise<SaveOutcome> | null>(null);
    const lastCompletedPayloadSignatureRef = useRef<string | null>(null);
    const saveConflictRef = useRef<SaveConflictState | null>(null);
    const canvasNodesRef = useRef<Node[]>([]);
    const canvasEdgesRef = useRef<Edge[]>([]);

    const setConflict = useCallback((conflict: SaveConflictState | null) => {
        saveConflictRef.current = conflict;
        setSaveConflictState(conflict);
    }, []);

    const advanceEpoch = useCallback(() => {
        sessionEpochRef.current += 1;
        inFlightSavePromiseRef.current = null;
        lastCompletedPayloadSignatureRef.current = null;
        setSavingFlow(false);
        setConflict(null);
        setSaveConflictPending(false);
    }, [setConflict]);

    const isMovedAway = useCallback((session: FlowDraftSession | null) => Boolean(session && movedAwayPathsRef.current.has(
        JSON.stringify([session.baseDocument.groupId, sessionBranchRef.current, session.path]),
    )), []);

    const setDraftPersistencePaused = useCallback((paused: boolean) => {
        // 改名锁可释放，但尚未切走的旧画布不能恢复编辑或保存。
        draftPersistencePausedRef.current = paused || isMovedAway(draftSessionRef.current);
        setDraftPersistencePausedState(draftPersistencePausedRef.current);
    }, [isMovedAway]);

    const setDraftSessionSync = useCallback((nextValue: SetStateAction<FlowDraftSession | null>) => {
        const nextSession = typeof nextValue === 'function'
            ? (nextValue as (current: FlowDraftSession | null) => FlowDraftSession | null)(draftSessionRef.current)
            : nextValue;
        if (!nextSession && draftSessionRef.current) {
            advanceEpoch();
            movedAwayPathsRef.current.clear();
        }
        draftSessionRef.current = nextSession;
        setDraftSession(nextSession);
        return nextSession;
    }, [advanceEpoch]);

    useEffect(() => () => {
        sessionEpochRef.current += 1;
        flowLoadSeqRef.current += 1;
    }, []);

    const flowDocument = draftSession?.workingDraft ?? null;
    const activeNodeId = draftSession?.selectedNodeId ?? null;
    const selectedTaskIds = draftSession?.selectedTaskIds ?? EMPTY_SELECTED_TASK_IDS;
    const staleDraft = draftSession?.conflict ?? null;
    const activeNode = useMemo(
        () => flattenFlowDocumentNodes(flowDocument).find((node) => node.taskId === activeNodeId) ?? null,
        [activeNodeId, flowDocument],
    );
    const nodeCount = useMemo(() => flattenFlowDocumentNodes(flowDocument).length, [flowDocument]);
    const baseDocument = draftSession?.baseDocument ?? null;
    const workingDraftSignature = useMemo(() => buildFlowDocumentSignature(flowDocument), [flowDocument]);
    const baseDraftSignature = useMemo(() => buildFlowDocumentSignature(baseDocument), [baseDocument]);
    const isDirty = draftSession !== null && workingDraftSignature !== baseDraftSignature;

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
        if (draftPersistencePausedRef.current || draftSessionRef.current?.conflict) return;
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
        options?: OpenFlowDocumentOptions,
    ) => {
        if (!groupId) return;
        const branch = options?.branch ?? sessionBranchRef.current;
        const rename = options?.rename;
        let snapshot: RecoverySnapshot | null;
        if (rename) {
            // 接管与恢复是同一次状态更新。不同基线保留旧版本号，必须由用户裁决。
            snapshot = rename.candidate;
            if (snapshot && sameFlowBusinessContent(rename.base, payload)) {
                snapshot = { ...snapshot, requiresConfirmation: false, baseDocumentHash: payload.documentHash,
                    baseDocumentUpdatedAt: payload.documentUpdatedAt };
            }
        } else if (options?.preferRecoverySnapshot === false) {
            removeRecoverySnapshot(groupId, path, branch);
            snapshot = null;
        } else {
            snapshot = readRecoverySnapshot(groupId, path, branch);
        }
        const nextSession = createFlowDraftSession({ path, serverDocument: payload, snapshot });
        const leavingMovedPath = isMovedAway(draftSessionRef.current);
        advanceEpoch();
        sessionBranchRef.current = branch;
        resetNodeEditorState();
        syncCanvasRefsFromDocument(nextSession.workingDraft);
        setActiveFlowPath(path);
        setDraftSessionSync(nextSession);
        if (!isMovedAway(nextSession)) {
            movedAwayPathsRef.current.clear();
            if (leavingMovedPath) setDraftPersistencePaused(false);
        }
        setDraftSaveState('idle');
        setDraftSavedAt(null);
        setDraftSaveError(null);
    }, [advanceEpoch, groupId, isMovedAway, resetNodeEditorState, setDraftPersistencePaused, setDraftSessionSync, syncCanvasRefsFromDocument]);

    const leaveCurrentFlow = useCallback((
        session?: FlowDraftSession | null,
        groupOverride: number | null = groupId,
    ) => {
        const sessionToLeave = session === undefined ? draftSessionRef.current : session;
        if (!groupOverride || !sessionToLeave || isMovedAway(sessionToLeave)) return null;
        cancelNodeEditorDraftFlush();
        const result = prepareSessionForLeave(sessionToLeave, pendingNodeEditorDraftRef.current, Date.now());
        setDraftSessionSync(result.nextSession);
        clearPendingNodeEditorDraft();
        if (!sessionToLeave.conflict) {
            if (result.snapshot) writeRecoverySnapshot(groupOverride, sessionToLeave.path, result.snapshot, sessionBranchRef.current);
            else removeRecoverySnapshot(groupOverride, sessionToLeave.path, sessionBranchRef.current);
        }
        return result;
    }, [cancelNodeEditorDraftFlush, clearPendingNodeEditorDraft, groupId, isMovedAway, pendingNodeEditorDraftRef, setDraftSessionSync]);

    const discardCurrentFlowDraft = useCallback((groupOverride: number | null = groupId) => {
        const sessionToDiscard = draftSessionRef.current;
        if (!groupOverride || !sessionToDiscard) return null;
        cancelNodeEditorDraftFlush();
        const result = prepareSessionForLeave(sessionToDiscard, pendingNodeEditorDraftRef.current, Date.now());
        setDraftSessionSync(result.nextSession);
        clearPendingNodeEditorDraft();
        removeRecoverySnapshot(groupOverride, sessionToDiscard.path, sessionBranchRef.current);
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
        const isSwitchingFlow = Boolean(isSwitchingPath && !options?.skipLeaveCurrent && !isMovedAway(currentSession));
        if (isSwitchingFlow && currentSession && !options?.force && !options?.canLeaveDirty && hasFlowDraftChanges(currentSession)) {
            return false;
        }

        const load = {
            seq: ++flowLoadSeqRef.current, epoch: sessionEpochRef.current, groupId, path: normalizedPath,
            branch: options?.branch ?? getActiveOfflineBranchForRequest(groupId) ?? 'main',
        };
        const canApply = () => {
            if (load.seq !== flowLoadSeqRef.current || load.epoch !== sessionEpochRef.current || load.groupId !== currentGroupIdRef.current) {
                options?.onSuperseded?.();
                return false;
            }
            return options?.canApply?.() ?? true;
        };
        if (isSwitchingFlow && currentSession) leaveCurrentFlow(currentSession);
        setFlowLoading(true);
        try {
            const payload = await getOfflineFlowDocument(load.groupId, load.path, { branch: load.branch });
            if (!canApply()) return false;
            applyFlowDocumentPayload(load.path, payload, { ...options, branch: load.branch });
            if (isSwitchingPath) resetExecutionAndSchedule?.();
            void Promise.resolve().then(() => loadScheduleSnapshot(load.path)).catch(() => undefined);
            return true;
        } catch (error) {
            if (!canApply()) return false;
            showFeedback({ tone: 'error', title: '任务打开失败', detail: getErrorMessage(error, '') });
            return false;
        } finally {
            if (load.seq === flowLoadSeqRef.current) setFlowLoading(false);
        }
    }, [applyFlowDocumentPayload, groupId, isMovedAway, leaveCurrentFlow, loadScheduleSnapshot, resetExecutionAndSchedule, showFeedback]);

    const resetAfterBranchSwitch = useCallback(() => {
        scopeRef.current = {};
        flowLoadSeqRef.current += 1;
        advanceEpoch();
        draftSessionRef.current = null;
        setDraftSession(null);
        movedAwayPathsRef.current.clear();
        setDraftPersistencePaused(false);
        canvasNodesRef.current = [];
        canvasEdgesRef.current = [];
        setActiveFlowPath(null);
        setFlowLoading(false);
        resetNodeEditorState();
        setFlowCommitDirty(false);
        setFlowAhead(false);
        setDraftSaveState('idle');
        setDraftSavedAt(null);
        setDraftSaveError(null);
        resetExecutionAndSchedule?.();
    }, [advanceEpoch, resetExecutionAndSchedule, resetNodeEditorState, setDraftPersistencePaused]);

    useEffect(() => {
        if (currentGroupIdRef.current === groupId) return;
        leaveCurrentFlow(undefined, currentGroupIdRef.current);
        currentGroupIdRef.current = groupId;
        resetAfterBranchSwitch();
    }, [groupId, leaveCurrentFlow, resetAfterBranchSwitch]);

    const refreshCurrentFlowCommitStatus = useCallback(async () => {
        if (!groupId || !activeFlowPath || draftSessionRef.current?.baseDocument.groupId !== groupId) return;
        const epoch = sessionEpochRef.current;
        try {
            const result = await getOfflineFlowCommitStatus(groupId, activeFlowPath, { branch: sessionBranchRef.current });
            if (epoch === sessionEpochRef.current && result.groupId === groupId && result.flowPath === activeFlowPath) {
                setFlowCommitDirty(result.dirty);
                setFlowAhead(Boolean(result.ahead));
            }
        } catch {
            if (epoch !== sessionEpochRef.current) return;
            setFlowCommitDirty(false);
            setFlowAhead(false);
        }
    }, [activeFlowPath, groupId]);

    useEffect(() => {
        void refreshCurrentFlowCommitStatus();
    }, [refreshCurrentFlowCommitStatus]);

    const renameNode = useCallback((oldId: string, newId: string) => {
        if (draftPersistencePausedRef.current) return;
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
        if (draftPersistencePausedRef.current) return;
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

    const currentFor = useCallback((task: SaveTask) => {
        const current = draftSessionRef.current;
        return task.epoch === sessionEpochRef.current && task.groupId === currentGroupIdRef.current
            && task.branch === sessionBranchRef.current && current?.path === task.path
            && current.baseDocument.groupId === task.groupId && !isMovedAway(current) ? current : null;
    }, [isMovedAway]);

    // 普通、自动、冲突覆盖保存共用一次发送与收尾。只有同一代的队列项可以重新取最新草稿。
    const persistDraftNow = useCallback(async (task: SaveTask, options: SaveOptions, queued: boolean): Promise<SaveOutcome> => {
        const { groupId, branch, path } = task;
        const current = currentFor(task);
        if (!current || current.conflict || draftPersistencePausedRef.current) return 'cancelled';
        if (saveConflictRef.current && !options.overwrite) return 'conflict';
        if (queued && !options.overwrite && !options.nodeOverride && !hasFlowDraftChanges(current)
            && !hasPendingNodeEditorDraftChanges(current, pendingNodeEditorDraftRef.current)) return 'saved';

        const latest = options.overwrite ? await getOfflineFlowDocument(groupId, path, { branch }) : null;
        if (options.overwrite && (!currentFor(task) || draftPersistencePausedRef.current)) return 'cancelled';
        const prepared = prepareCurrentSessionForSave(options.nodeOverride);
        if (!prepared) return 'cancelled';
        const session = latest ? forceOverwriteRebase(prepared.sessionForSave, latest) : prepared.sessionForSave;
        // 覆盖未成功前不把最新 hash 发布为本地基线，否则网络错误后会变成静默覆盖。
        setDraftSessionSync(prepared.sessionForSave);
        const sentDraft = structuredClone(session.workingDraft);
        const request = buildSaveFlowDocumentRequest(groupId, session);
        const response = await saveOfflineFlowDocument(request, { branch });
        const active = currentFor(task);
        if (!active) return 'cancelled';
        const pending = pendingNodeEditorDraftRef.current;
        const merged = rebaseFlowDraftSession(sentDraft, response, pending ? flushNodeEditorDraft(active, pending) : active);
        setDraftSessionSync(merged);
        setConflict(null);
        if (hasFlowDraftChanges(merged)) {
            lastCompletedPayloadSignatureRef.current = computePutPayloadSignature(groupId, session);
            writeRecoverySnapshot(groupId, path, buildRecoverySnapshotFromSession(merged, Date.now()), branch);
        } else {
            lastCompletedPayloadSignatureRef.current = null;
            removeRecoverySnapshot(groupId, path, branch);
        }
        setDraftSaveState('saved');
        setDraftSavedAt(Date.now());
        setDraftSaveError(null);
        await Promise.all([refreshCurrentFlowCommitStatus(), options.refreshRepo ? refreshRepoStatus() : undefined]);
        return currentFor(task) ? 'saved' : 'cancelled';
    }, [currentFor, pendingNodeEditorDraftRef, prepareCurrentSessionForSave, refreshCurrentFlowCommitStatus,
        refreshRepoStatus, setConflict, setDraftSessionSync]);

    const persistDraft = useCallback((options: SaveOptions = {}): Promise<boolean> => {
        const current = draftSessionRef.current;
        if (isMovedAway(current)) {
            showFeedback({ tone: 'info', title: '该任务已重命名到新路径，请点击新任务打开后再保存', detail: '' });
            return Promise.resolve(false);
        }
        if (!groupId || !current || current.path !== activeFlowPath || current.conflict || draftPersistencePausedRef.current
            || (saveConflictRef.current && !options.overwrite)) return Promise.resolve(false);
        const task: SaveTask = { taskId: ++saveTaskSeqRef.current, epoch: sessionEpochRef.current,
            groupId, path: current.path, branch: sessionBranchRef.current };
        const counts = inFlightCountByEpochRef.current;
        counts.set(task.epoch, (counts.get(task.epoch) ?? 0) + 1);
        setSavingFlow(true);
        setDraftSaveState('saving');
        const previous = inFlightSavePromiseRef.current;
        const run = previous
            ? previous.then(outcome => outcome === 'conflict' ? outcome : persistDraftNow(task, options, true))
            : persistDraftNow(task, options, false);
        const settled = run.catch((error: unknown): SaveOutcome => {
            const active = currentFor(task);
            if (!active) return 'cancelled';
            if (isSaveConflictError(error)) {
                setConflict({ path: task.path });
                setDraftSaveState('idle');
                const pending = pendingNodeEditorDraftRef.current;
                const local = pending ? flushNodeEditorDraft(active, pending) : active;
                writeRecoverySnapshot(groupId, task.path, buildRecoverySnapshotFromSession(local, Date.now()), task.branch);
                return 'conflict';
            }
            setDraftSaveState('error');
            setDraftSaveError(getErrorMessage(error, ''));
            return 'failed';
        }).finally(() => {
            const remaining = counts.get(task.epoch)! - 1;
            if (remaining) counts.set(task.epoch, remaining);
            else counts.delete(task.epoch);
            if (task.epoch === sessionEpochRef.current && !remaining) {
                inFlightSavePromiseRef.current = null;
                setSavingFlow(false);
            }
        });
        inFlightSavePromiseRef.current = settled;
        return settled.then(outcome => outcome === 'saved' && !!currentFor(task));
    }, [activeFlowPath, currentFor, groupId, isMovedAway, pendingNodeEditorDraftRef, persistDraftNow, setConflict, showFeedback]);

    const flushDraftNow = useCallback(() => persistDraft(), [persistDraft]);

    const flushDraftForCommit = useCallback(async () => {
        const epoch = sessionEpochRef.current;
        if (!await persistDraft() || epoch !== sessionEpochRef.current) return false;
        const current = draftSessionRef.current;
        if (!current || hasFlowDraftChanges(current) || hasPendingNodeEditorDraftChanges(current, pendingNodeEditorDraftRef.current)) {
            showFeedback({ tone: 'error', title: '已取消本次提交',
                detail: '当前任务还有未保存成功的修改（如未填写完整的字段映射），为避免提交不完整内容已取消本次提交；请补全配置后再保存提交，或选择「仅提交已保存内容」',
            }, 60_000);
            return false;
        }
        return true;
    }, [pendingNodeEditorDraftRef, persistDraft, showFeedback]);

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

    const getDraftRenameSnapshot = useCallback((): DraftRenameGuardSnapshot => {
        const session = draftSessionRef.current;
        const epoch = sessionEpochRef.current;
        const branch = sessionBranchRef.current;
        const savingCount = inFlightCountByEpochRef.current.get(epoch) ?? 0;
        const scope = scopeRef.current;
        return {
            session, epoch, branch, savingCount, scope,
            activeFlowPath: session?.path ?? null,
            isSaving: savingCount > 0,
            hasSaveConflict: saveConflictRef.current !== null,
            nodeEditorOpen: nodeEditorOpenRef.current,
            inFlightSavePromise: inFlightSavePromiseRef.current,
            markMovedAway: () => {
                if (session && scopeRef.current === scope) {
                    movedAwayPathsRef.current.add(JSON.stringify([session.baseDocument.groupId, branch, session.path]));
                }
            },
        };
    }, []);

    const persistableSignature = useMemo(() => groupId && activeFlowPath && flowDocument && baseDocument && isDirty
        ? computePutPayloadSignature(groupId, { path: activeFlowPath, workingDraft: flowDocument, baseDocument }) : null,
    [groupId, activeFlowPath, flowDocument, baseDocument, isDirty]);
    const incompleteDraft = isDirty && persistableSignature !== null && persistableSignature === lastCompletedPayloadSignatureRef.current;
    useEffect(() => {
        if (!isDirty || incompleteDraft || saveConflictState || staleDraft || nodeEditorOpen || draftPersistencePaused
            || isMovedAway(draftSessionRef.current)) return;
        const epoch = sessionEpochRef.current;
        const timer = setTimeout(() => {
            if (epoch === sessionEpochRef.current && !isMovedAway(draftSessionRef.current)) void persistDraft();
        }, 2000);
        return () => clearTimeout(timer);
    }, [isDirty, incompleteDraft, workingDraftSignature, saveConflictState, staleDraft, nodeEditorOpen, draftPersistencePaused, isMovedAway, persistDraft]);

    const commitCurrentFlow = useCallback(async (
        message: string,
        mode: 'save-and-commit' | 'saved-only',
    ) => {
        if (!groupId || !activeFlowPath) return false;
        try {
            const currentSession = draftSessionRef.current;
            if (!currentSession || currentSession.conflict || saveConflictRef.current || draftPersistencePausedRef.current || isMovedAway(currentSession)) return false;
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
                const saved = await flushDraftForCommit();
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
        flushDraftForCommit,
        isMovedAway,
        refreshCurrentFlowCommitStatus,
        refreshRepoStatus,
        showFeedback,
        validateDocumentForAction,
    ]);

    const restoreStaleDraft = useCallback(() => {
        if (!draftSessionRef.current?.conflict) return;
        const restored = resolveDraftConflict(draftSessionRef.current, 'restore-local');
        syncCanvasRefsFromDocument(restored.workingDraft);
        setDraftSessionSync(restored);
        showFeedback({
            tone: 'info',
            title: '已恢复旧草稿',
            detail: '',
        });
    }, [setDraftSessionSync, showFeedback, syncCanvasRefsFromDocument]);

    const discardStaleDraft = useCallback(() => {
        if (!groupId || !activeFlowPath) return;
        removeRecoverySnapshot(groupId, activeFlowPath, sessionBranchRef.current);
        setDraftSessionSync((current) => current ? resolveDraftConflict(current, 'load-server') : current);
        showFeedback({
            tone: 'info',
            title: '已丢弃本地草稿',
            detail: '',
        });
    }, [activeFlowPath, groupId, setDraftSessionSync, showFeedback]);

    const closeSaveConflict = useCallback(() => {
        if (!saveConflictPending && saveConflictRef.current) setConflict({ ...saveConflictRef.current, deferred: true });
    }, [saveConflictPending, setConflict]);

    const discardSaveConflict = useCallback(async () => {
        if (!saveConflictRef.current || saveConflictPending) return;
        const epoch = sessionEpochRef.current;
        setSaveConflictPending(true);
        try {
            await openFlowDocument(saveConflictRef.current.path, { preferRecoverySnapshot: false, branch: sessionBranchRef.current });
        } finally {
            if (epoch === sessionEpochRef.current) setSaveConflictPending(false);
        }
    }, [openFlowDocument, saveConflictPending]);

    const overwriteSaveConflict = useCallback(async () => {
        if (!saveConflictRef.current || saveConflictPending) return;
        const epoch = sessionEpochRef.current;
        setSaveConflictPending(true);
        try {
            const saved = await persistDraft({ overwrite: true, refreshRepo: true });
            if (epoch !== sessionEpochRef.current) return;
            showFeedback(saved ? { tone: 'success', title: '任务已保存', detail: '' }
                : { tone: 'error', title: '覆盖保存失败', detail: '请确认服务器版本后重试' });
        } finally {
            if (epoch === sessionEpochRef.current) setSaveConflictPending(false);
        }
    }, [persistDraft, saveConflictPending, showFeedback]);

    return {
        activeFlowPath,
        sessionBranch: draftSession ? sessionBranchRef.current : null,
        incompleteDraft,
        flushDraftForCommit,
        reopenSaveConflict: () => { if (saveConflictRef.current) setConflict({ path: saveConflictRef.current.path }); },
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

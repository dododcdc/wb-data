import {
    useCallback,
    useEffect,
    useLayoutEffect,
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
    type CommitResult,
    type NodePosition,
    type OfflineFlowDocument,
    type OfflineFlowNode,
    type OfflineFlowNodeKind,
} from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getErrorMessage, getSafeDisplayText } from '../../../utils/error';
import { captureOfflineBranchGuard, getActiveOfflineBranchForRequest } from '../../../utils/offlineBranchStore';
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

export interface CommitCurrentFlowOptions {
    includePendingDeletions?: boolean;
    branch?: string;
    suppressFeedback?: boolean;
    shouldContinue?: () => boolean;
    onSuccessResult?: (result: CommitResult) => void;
    onError?: (error: unknown) => void;
}

export interface FlowCommitStatusQueryOptions {
    branch?: string;
    expected?: { groupId: number; flowPath: string };
}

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
    refreshRepoStatus: (options?: { branch?: string }) => Promise<void>;
    resetExecutionAndSchedule?: () => void;
}

export interface OpenFlowDocumentOptions {
    branch?: string;
    preferRecoverySnapshot?: boolean;
    force?: boolean;
    canLeaveDirty?: boolean;
    skipLeaveCurrent?: boolean;
    canApply?: () => boolean;
    onSuperseded?: () => void;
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
    epoch: number;
    branch: string;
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
    const [flowCommitStatusStale, setFlowCommitStatusStale] = useState(false);
    const flowStatusSeqByKeyRef = useRef<Map<string, number>>(new Map());
    const flowStatusCacheRef = useRef<Map<string, { dirty: boolean; ahead: boolean }>>(new Map());
    const flowStatusCacheGenRef = useRef(0);
    const [saveConflictState, setSaveConflictState] = useState<SaveConflictState | null>(null);
    const [saveConflictPending, setSaveConflictPending] = useState(false);
    const [draftSaveState, setDraftSaveState] = useState<'idle' | 'saving' | 'saved' | 'error'>('idle');
    const [draftSavedAt, setDraftSavedAt] = useState<number | null>(null);
    const [draftSaveError, setDraftSaveError] = useState<string | null>(null);
    const [draftPersistencePaused, setDraftPersistencePausedState] = useState(false);
    const mountedRef = useRef(true);
    const currentGroupIdRef = useRef<number | null>(groupId);
    const activeFlowPathRef = useRef<string | null>(activeFlowPath);
    const sessionEpochRef = useRef(1);
    const scopeRef = useRef({});
    const [sessionBranch, setSessionBranch] = useState<string>(() => (
        groupId ? (getActiveOfflineBranchForRequest(groupId) ?? '') : ''
    ));
    const sessionBranchRef = useRef(sessionBranch);
    const selectSessionBranch = useCallback((branch: string) => {
        sessionBranchRef.current = branch;
        setSessionBranch(branch);
    }, []);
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
        setFlowLoading(false);
        setSavingFlow(false);
        setConflict(null);
        setSaveConflictPending(false);
        setDraftSaveState('idle');
    }, [setConflict]);

    useLayoutEffect(() => {
        mountedRef.current = true;
        return () => {
            mountedRef.current = false;
            sessionEpochRef.current += 1;
            flowLoadSeqRef.current += 1;
        };
    }, []);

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

    const sessionKeyString = groupId && activeFlowPath ? `${groupId}::${sessionBranch}::${activeFlowPath}` : 'empty';
    const currentSessionInfoRef = useRef<{ groupId: number | null; flowPath: string | null; branch: string; key: string }>({
        groupId,
        flowPath: activeFlowPath,
        branch: sessionBranch,
        key: sessionKeyString,
    });
    currentSessionInfoRef.current = { groupId, flowPath: activeFlowPath, branch: sessionBranch, key: sessionKeyString };

    useEffect(() => {
        const onBranchChanged = (event: Event) => {
            const detail = (event as CustomEvent<{ groupId?: number; branch?: string }>).detail;
            if (groupId && detail?.groupId === groupId) {
                advanceEpoch();
                // A loaded draft keeps its origin until reset; never relabel its content.
                if (!draftSessionRef.current) {
                    selectSessionBranch(detail.branch || getActiveOfflineBranchForRequest(groupId) || '');
                }
            }
        };
        window.addEventListener('wbdata:offline-branch-changed', onBranchChanged);
        return () => window.removeEventListener('wbdata:offline-branch-changed', onBranchChanged);
    }, [advanceEpoch, groupId, selectSessionBranch]);

    useLayoutEffect(() => {
        const cached = flowStatusCacheRef.current.get(sessionKeyString);
        setFlowCommitDirty(cached ? cached.dirty : false);
        setFlowAhead(cached ? cached.ahead : false);
        setFlowCommitStatusStale(true);
    }, [sessionKeyString]);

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

    useLayoutEffect(() => {
        activeFlowPathRef.current = activeFlowPath;
    }, [activeFlowPath]);

    const captureSessionGuard = useCallback(() => {
        const epoch = sessionEpochRef.current;
        const path = activeFlowPathRef.current;
        return () => mountedRef.current && sessionEpochRef.current === epoch && activeFlowPathRef.current === path;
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
                snapshot = {
                    ...snapshot,
                    requiresConfirmation: false,
                    baseDocumentHash: payload.documentHash,
                    baseDocumentUpdatedAt: payload.documentUpdatedAt,
                };
            }
        } else if (options?.preferRecoverySnapshot === false) {
            cancelNodeEditorDraftFlush();
            removeRecoverySnapshot(groupId, path, branch);
            snapshot = null;
        } else {
            snapshot = readRecoverySnapshot(groupId, path, branch);
        }
        const nextSession = createFlowDraftSession({ path, serverDocument: payload, snapshot });
        const leavingMovedPath = isMovedAway(draftSessionRef.current);
        advanceEpoch();
        selectSessionBranch(branch);
        activeFlowPathRef.current = path;
        resetNodeEditorState();
        clearPendingNodeEditorDraft();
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
    }, [
        advanceEpoch,
        cancelNodeEditorDraftFlush,
        clearPendingNodeEditorDraft,
        groupId,
        isMovedAway,
        resetNodeEditorState,
        selectSessionBranch,
        setDraftPersistencePaused,
        setDraftSessionSync,
        syncCanvasRefsFromDocument,
    ]);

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
        if (result.snapshot) {
            writeRecoverySnapshot(groupOverride, sessionToLeave.path, result.snapshot, sessionBranchRef.current);
        } else if (sessionToLeave.conflict) {
            writeRecoverySnapshot(groupOverride, sessionToLeave.path, sessionToLeave.conflict.snapshot, sessionBranchRef.current);
        } else {
            removeRecoverySnapshot(groupOverride, sessionToLeave.path, sessionBranchRef.current);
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
        const isSameBranch = options?.branch ? () => true : captureOfflineBranchGuard(groupId);
        const canApply = () => {
            if (
                !mountedRef.current
                || load.seq !== flowLoadSeqRef.current
                || load.epoch !== sessionEpochRef.current
                || load.groupId !== currentGroupIdRef.current
                || !isSameBranch()
            ) {
                options?.onSuperseded?.();
                return false;
            }
            return options?.canApply?.() ?? true;
        };
        if (isSwitchingFlow && currentSession) leaveCurrentFlow(currentSession);
        setFlowLoading(true);
        try {
            const payload = await getOfflineFlowDocument(load.groupId, load.path, { branch: load.branch });
            if (!canApply() || payload.groupId !== load.groupId || payload.path !== load.path) return false;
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
        activeFlowPathRef.current = null;
        setActiveFlowPath(null);
        selectSessionBranch(groupId ? getActiveOfflineBranchForRequest(groupId) ?? '' : '');
        resetNodeEditorState();
        flowStatusCacheGenRef.current += 1;
        flowStatusCacheRef.current.clear();
        setFlowCommitDirty(false);
        setFlowAhead(false);
        setFlowCommitStatusStale(false);
        setDraftSavedAt(null);
        setDraftSaveError(null);
        resetExecutionAndSchedule?.();
    }, [
        advanceEpoch,
        groupId,
        resetExecutionAndSchedule,
        resetNodeEditorState,
        selectSessionBranch,
        setDraftPersistencePaused,
    ]);

    useLayoutEffect(() => {
        if (currentGroupIdRef.current === groupId) return;
        leaveCurrentFlow(undefined, currentGroupIdRef.current);
        currentGroupIdRef.current = groupId;
        resetAfterBranchSwitch();
    }, [groupId, leaveCurrentFlow, resetAfterBranchSwitch]);

    const refreshCurrentFlowCommitStatus = useCallback(async (options?: FlowCommitStatusQueryOptions) => {
        const info = currentSessionInfoRef.current;
        // Stale caller (e.g. late commit from another flow) must not fire GET or touch per-key seq.
        if (options?.expected && (info.groupId !== options.expected.groupId || info.flowPath !== options.expected.flowPath)) {
            return;
        }
        const targetGroupId = info.groupId;
        const targetFlowPath = info.flowPath;
        if (!targetGroupId || !targetFlowPath) {
            setFlowCommitDirty(false);
            setFlowAhead(false);
            setFlowCommitStatusStale(false);
            return;
        }
        const targetBranch = options?.branch ?? info.branch;
        const keyString = `${targetGroupId}::${targetBranch}::${targetFlowPath}`;
        const nextSeq = (flowStatusSeqByKeyRef.current.get(keyString) ?? 0) + 1;
        flowStatusSeqByKeyRef.current.set(keyString, nextSeq);
        const gen = flowStatusCacheGenRef.current;

        try {
            const result = targetBranch
                ? await getOfflineFlowCommitStatus(targetGroupId, targetFlowPath, { branch: targetBranch })
                : await getOfflineFlowCommitStatus(targetGroupId, targetFlowPath);
            if (gen !== flowStatusCacheGenRef.current) return;
            if (flowStatusSeqByKeyRef.current.get(keyString) !== nextSeq) return;
            if (result.groupId !== targetGroupId || result.flowPath !== targetFlowPath) return;

            const value = { dirty: Boolean(result.dirty), ahead: Boolean(result.ahead) };
            flowStatusCacheRef.current.set(keyString, value);
            if (currentSessionInfoRef.current.key === keyString) {
                setFlowCommitDirty(value.dirty);
                setFlowAhead(value.ahead);
                setFlowCommitStatusStale(false);
            }
        } catch {
            // Keep last values for THIS key only; never carry another key's values or clear to false here.
            if (
                gen === flowStatusCacheGenRef.current
                && flowStatusSeqByKeyRef.current.get(keyString) === nextSeq
                && currentSessionInfoRef.current.key === keyString
            ) {
                setFlowCommitStatusStale(true);
            }
        }
    }, []);

    useEffect(() => {
        void refreshCurrentFlowCommitStatus();
    }, [refreshCurrentFlowCommitStatus, sessionKeyString]);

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
        return mountedRef.current
            && task.epoch === sessionEpochRef.current
            && task.groupId === currentGroupIdRef.current
            && task.branch === sessionBranchRef.current
            && current?.path === task.path
            && current.baseDocument.groupId === task.groupId
            && !isMovedAway(current)
            ? current
            : null;
    }, [isMovedAway]);

    // 普通、自动、冲突覆盖保存共用一次发送与收尾。只有同一代的队列项可以重新取最新草稿。
    const persistDraftNow = useCallback(async (task: SaveTask, options: SaveOptions, queued: boolean): Promise<SaveOutcome> => {
        const { groupId: taskGroupId, branch, path } = task;
        const current = currentFor(task);
        if (!current || current.conflict || draftPersistencePausedRef.current) return 'cancelled';
        if (saveConflictRef.current && !options.overwrite) return 'conflict';
        if (queued && !options.overwrite && !options.nodeOverride && !hasFlowDraftChanges(current)
            && !hasPendingNodeEditorDraftChanges(current, pendingNodeEditorDraftRef.current)) return 'saved';

        const isSameBranch = captureOfflineBranchGuard(taskGroupId);
        const latest = options.overwrite ? await getOfflineFlowDocument(taskGroupId, path, { branch }) : null;
        if (options.overwrite && (!currentFor(task) || draftPersistencePausedRef.current || !isSameBranch())) {
            if (!isSameBranch()) {
                showFeedback({
                    tone: 'error',
                    title: '当前分支已切换，已保留你的本地修改',
                    detail: '为避免覆盖其他分支，请切回原分支后重新处理冲突',
                });
            }
            return 'cancelled';
        }
        const prepared = prepareCurrentSessionForSave(options.nodeOverride);
        if (!prepared) return 'cancelled';
        const session = latest ? forceOverwriteRebase(prepared.sessionForSave, latest) : prepared.sessionForSave;
        // 覆盖未成功前不把最新 hash 发布为本地基线，否则网络错误后会变成静默覆盖。
        setDraftSessionSync(prepared.sessionForSave);
        const sentDraft = structuredClone(session.workingDraft);
        const request = buildSaveFlowDocumentRequest(taskGroupId, session);
        const response = await saveOfflineFlowDocument(request, { branch });
        const active = currentFor(task);
        if (!active) return 'cancelled';
        const pending = pendingNodeEditorDraftRef.current;
        const merged = rebaseFlowDraftSession(sentDraft, response, pending ? flushNodeEditorDraft(active, pending) : active);
        setDraftSessionSync(merged);
        setConflict(null);
        if (hasFlowDraftChanges(merged)) {
            lastCompletedPayloadSignatureRef.current = computePutPayloadSignature(taskGroupId, session);
            writeRecoverySnapshot(taskGroupId, path, buildRecoverySnapshotFromSession(merged, Date.now()), branch);
        } else {
            lastCompletedPayloadSignatureRef.current = null;
            removeRecoverySnapshot(taskGroupId, path, branch);
        }
        setDraftSaveState('saved');
        setDraftSavedAt(Date.now());
        setDraftSaveError(null);
        await Promise.allSettled([
            refreshCurrentFlowCommitStatus({ branch }),
            options.refreshRepo ? refreshRepoStatus({ branch }) : Promise.resolve(),
        ]);
        return currentFor(task) ? 'saved' : 'cancelled';
    }, [currentFor, pendingNodeEditorDraftRef, prepareCurrentSessionForSave, refreshCurrentFlowCommitStatus,
        refreshRepoStatus, setConflict, setDraftSessionSync, showFeedback]);

    const persistDraft = useCallback((options: SaveOptions & { branch?: string } = {}): Promise<boolean> => {
        const current = draftSessionRef.current;
        if (isMovedAway(current)) {
            showFeedback({ tone: 'info', title: '该任务已重命名到新路径，请点击新任务打开后再保存', detail: '' });
            return Promise.resolve(false);
        }
        if (!groupId || groupId !== currentGroupIdRef.current || !current || current.path !== activeFlowPath
            || activeFlowPath !== activeFlowPathRef.current || current.conflict || draftPersistencePausedRef.current
            || (saveConflictRef.current && !options.overwrite)) return Promise.resolve(false);
        const branch = options.branch ?? sessionBranchRef.current;
        if (!branch || branch !== sessionBranchRef.current) return Promise.resolve(false);
        const task: SaveTask = { taskId: ++saveTaskSeqRef.current, epoch: sessionEpochRef.current,
            groupId, path: current.path, branch };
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
            const pending = pendingNodeEditorDraftRef.current;
            const local = pending ? flushNodeEditorDraft(active, pending) : active;
            writeRecoverySnapshot(groupId, task.path, buildRecoverySnapshotFromSession(local, Date.now()), task.branch);
            if (isSaveConflictError(error)) {
                setConflict({ epoch: task.epoch, branch: task.branch, path: task.path });
                setDraftSaveState('idle');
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

    const flushDraftNow = useCallback((branch?: string) => persistDraft({ branch }), [persistDraft]);

    const hasUnsavedChanges = useCallback(() => {
        const current = draftSessionRef.current;
        return Boolean(current && hasFlowDraftChanges(current))
            || hasPendingNodeEditorDraftChanges(current, pendingNodeEditorDraftRef.current);
    }, [pendingNodeEditorDraftRef]);

    const flushDraftForCommit = useCallback(async (branch?: string) => {
        const epoch = sessionEpochRef.current;
        if (!await persistDraft({ branch }) || epoch !== sessionEpochRef.current) return false;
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
        if (!hasUnsavedChanges()) return true;
        return persistDraft();
    }, [hasUnsavedChanges, persistDraft]);

    const waitForInFlightSave = useCallback(async (): Promise<void> => {
        const pending = inFlightSavePromiseRef.current;
        if (pending) {
            await pending.catch(() => undefined);
        }
    }, []);

    const hasInFlightSave = useCallback(() => inFlightSavePromiseRef.current !== null, []);

    const getLatestFlowDocument = useCallback(() => draftSessionRef.current?.workingDraft ?? null, []);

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
            || isMovedAway(draftSessionRef.current)) {
            return;
        }
        const epoch = sessionEpochRef.current;
        let cancelled = false;
        let timer: ReturnType<typeof setTimeout> | null = null;
        const scheduleCheck = () => {
            timer = setTimeout(() => {
                if (cancelled || epoch !== sessionEpochRef.current || isMovedAway(draftSessionRef.current)) return;
                const loadedBranch = sessionBranchRef.current;
                const globalBranch = groupId ? getActiveOfflineBranchForRequest(groupId) ?? 'main' : null;
                if (globalBranch !== loadedBranch) {
                    // Global storage branch drifted from loaded session branch: pause auto-save write
                    // (keep dirty state and recovery snapshot, no error toast) and re-check next window.
                    scheduleCheck();
                    return;
                }
                void persistDraft();
            }, 2000);
        };
        scheduleCheck();
        return () => {
            cancelled = true;
            clearTimeout(timer!);
        };
    }, [isDirty, incompleteDraft, workingDraftSignature, saveConflictState, staleDraft, nodeEditorOpen, draftPersistencePaused, isMovedAway, persistDraft, groupId]);

    const commitCurrentFlow = useCallback(async (
        message: string,
        mode: 'save-and-commit' | 'saved-only',
        options?: CommitCurrentFlowOptions,
    ) => {
        if (!groupId || !activeFlowPath) return false;
        const startGroupId = groupId;
        const startFlowPath = activeFlowPath;
        const startBranch = options?.branch ?? sessionBranchRef.current;
        const isSameBranch = captureOfflineBranchGuard(groupId);
        const isSameSession = captureSessionGuard();
        const isSessionContextSame = () => isSameSession() && isSameBranch() && currentGroupIdRef.current === startGroupId
            && activeFlowPathRef.current === startFlowPath
            && (!options?.shouldContinue || options.shouldContinue());
        try {
            const currentSession = draftSessionRef.current;
            if (!currentSession || currentSession.conflict || saveConflictRef.current || draftPersistencePausedRef.current || isMovedAway(currentSession)) return false;
            const pendingDraft = pendingNodeEditorDraftRef.current;
            const pendingDraftChanged = hasPendingNodeEditorDraftChanges(currentSession, pendingDraft);
            // 提交前校验数据源/Transfer 完整性（不校验连通性）
            if (!validateDocumentForAction()) {
                options?.onError?.(new Error('请先完善当前任务的节点配置后再提交'));
                return false;
            }
            if (
                mode === 'save-and-commit'
                && currentSession
                && (hasFlowDraftChanges(currentSession) || pendingDraftChanged)
            ) {
                const saved = await flushDraftForCommit(options?.branch);
                if (!isSessionContextSame()) return false;
                if (!saved) {
                    options?.onError?.(new Error('当前任务未保存改动保存失败，请检查节点配置后重试'));
                    return false;
                }
            }
            // Recheck frozen session context after save and before POST commit.
            if (!isSessionContextSame()) {
                options?.onError?.(new Error('当前分支或任务已切换，已中止提交'));
                return false;
            }
            const commitOptions: { includePendingDeletions?: boolean; branch?: string } = {};
            if (options?.includePendingDeletions !== undefined) {
                commitOptions.includePendingDeletions = options.includePendingDeletions;
            }
            if (startBranch) commitOptions.branch = startBranch;
            const result = Object.keys(commitOptions).length > 0
                ? await commitOfflineCurrentFlow(groupId, activeFlowPath, message, commitOptions)
                : await commitOfflineCurrentFlow(groupId, activeFlowPath, message);
            if (!isSessionContextSame()) return false;
            if (result.success) {
                // Single refresh scheduling source: session refreshes itself only for direct callers
                // without suppressFeedback; workflow refreshes once when suppressFeedback=true.
                if (!options?.suppressFeedback && isSessionContextSame()) {
                    try {
                        void Promise.allSettled([
                            refreshRepoStatus({ branch: startBranch }),
                            refreshCurrentFlowCommitStatus({
                                branch: startBranch || undefined,
                                expected: { groupId: startGroupId, flowPath: startFlowPath },
                            }),
                        ]);
                    } catch { /* background status refresh is best-effort */ }
                }
                if (options?.suppressFeedback) {
                    try { options.onSuccessResult?.(result); } catch { /* consumer callback errors must not break commit */ }
                } else {
                    showFeedback({
                        tone: 'success',
                        title: getSafeDisplayText(result.message, '当前任务提交成功'),
                        detail: '',
                    });
                }
            } else if (options?.suppressFeedback) {
                try {
                    options.onError?.(new Error(getSafeDisplayText(result.message, '提交未生效，请稍后重试')));
                } catch { /* ignore consumer callback throw */ }
            }
            return result.success;
        } catch (error) {
            if (!isSessionContextSame()) return false;
            if (options?.suppressFeedback) {
                try { options.onError?.(error); } catch { /* ignore consumer callback throw */ }
            } else {
                showFeedback({ tone: 'error', title: '当前任务提交失败', detail: getErrorMessage(error, '') });
            }
            return false;
        }
    }, [
        activeFlowPath,
        captureSessionGuard,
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

    const checkConflict = useCallback((conflict: SaveConflictState) => {
        if (!mountedRef.current || !groupId) return false;
        if (conflict.epoch === sessionEpochRef.current && conflict.branch === sessionBranchRef.current
            && (getActiveOfflineBranchForRequest(groupId) ?? 'main') === conflict.branch) return true;
        showFeedback({
            tone: 'error', title: '当前分支已切换，已保留你的本地修改',
            detail: '为避免覆盖其他分支，请切回原分支后重新处理冲突',
        });
        return false;
    }, [groupId, showFeedback]);

    const discardSaveConflict = useCallback(async () => {
        if (!saveConflictState || saveConflictPending || !checkConflict(saveConflictState)) return;
        const isSameSession = captureSessionGuard();
        setSaveConflictPending(true);
        try {
            await openFlowDocument(saveConflictState.path, { preferRecoverySnapshot: false, branch: saveConflictState.branch });
        } finally {
            if (isSameSession()) setSaveConflictPending(false);
        }
    }, [captureSessionGuard, checkConflict, openFlowDocument, saveConflictPending, saveConflictState]);

    const overwriteSaveConflict = useCallback(async () => {
        if (!groupId || !saveConflictState || flowLoading || saveConflictPending || !checkConflict(saveConflictState)) return;
        const isSameSession = captureSessionGuard();
        const isSameBranch = captureOfflineBranchGuard(groupId);
        setSaveConflictPending(true);
        try {
            const saved = await persistDraft({ overwrite: true, refreshRepo: true, branch: saveConflictState.branch });
            if (!isSameSession() || !isSameBranch()) return;
            showFeedback(saved
                ? { tone: 'success', title: '任务已保存', detail: '' }
                : { tone: 'error', title: '覆盖保存失败', detail: '请确认服务器版本后重试' });
        } catch (error) {
            if (!isSameSession() || !isSameBranch()) return;
            const detail = isSaveConflictError(error)
                ? '服务器版本再次变化，请确认后重试'
                : getErrorMessage(error, '');
            showFeedback({ tone: 'error', title: '覆盖保存失败', detail });
        } finally {
            if (isSameSession()) setSaveConflictPending(false);
        }
    }, [captureSessionGuard, checkConflict, flowLoading, groupId, persistDraft, saveConflictPending, saveConflictState, showFeedback]);

    return {
        captureSessionGuard,
        activeFlowPath,
        sessionBranch,
        incompleteDraft,
        flushDraftForCommit,
        reopenSaveConflict: () => {
            const conflict = saveConflictRef.current;
            if (conflict) setConflict({ epoch: conflict.epoch, branch: conflict.branch, path: conflict.path });
        },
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
        flowCommitStatusStale,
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
        hasUnsavedChanges,
        flushPendingDraftIfDirty,
        waitForInFlightSave,
        hasInFlightSave,
        getLatestFlowDocument,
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

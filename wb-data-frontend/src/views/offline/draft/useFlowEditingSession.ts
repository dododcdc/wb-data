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

export interface UseFlowEditingSessionParams {
    groupId: number | null;
    loadScheduleSnapshot: (path: string) => Promise<void>;
    showFeedback: (payload: FeedbackPayload) => void;
    refreshRepoStatus: (options?: { branch?: string }) => Promise<void>;
    resetExecutionAndSchedule?: () => void;
}

export interface OpenFlowDocumentOptions {
    branch?: string;
    preferRecoverySnapshot?: boolean;
    force?: boolean;
    canLeaveDirty?: boolean;
    skipLeaveCurrent?: boolean;
}

interface SaveConflictState {
    epoch: number;
    branch: string;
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
    const [flowCommitStatusStale, setFlowCommitStatusStale] = useState(false);
    const flowStatusSeqByKeyRef = useRef<Map<string, number>>(new Map());
    const flowStatusCacheRef = useRef<Map<string, { dirty: boolean; ahead: boolean }>>(new Map());
    const flowStatusCacheGenRef = useRef(0);
    const [saveConflictState, setSaveConflictState] = useState<SaveConflictState | null>(null);
    const [saveConflictPending, setSaveConflictPending] = useState(false);
    const [draftSaveState, setDraftSaveState] = useState<'idle' | 'saving' | 'saved' | 'error'>('idle');
    const [draftSavedAt, setDraftSavedAt] = useState<number | null>(null);
    const [draftSaveError, setDraftSaveError] = useState<string | null>(null);
    const currentGroupIdRef = useRef<number | null>(groupId);
    const mountedRef = useRef(true);
    const sessionEpochRef = useRef(0);
    const flowLoadSeqRef = useRef(0);
    const sessionGroupRef = useRef(groupId);
    const saveSeqRef = useRef(0);
    const invalidateSession = useCallback(() => {
        sessionEpochRef.current += 1;
        setFlowLoading(false);
        setSavingFlow(false);
        setSaveConflictPending(false);
        setSaveConflictState(null);
        setDraftSaveState('idle');
    }, []);

    useLayoutEffect(() => {
        mountedRef.current = true;
        return () => {
            mountedRef.current = false;
            sessionEpochRef.current += 1;
        };
    }, []);
    const draftSessionRef = useRef<FlowDraftSession | null>(null);
    const activeFlowPathRef = useRef<string | null>(null);
    const canvasNodesRef = useRef<Node[]>([]);
    const canvasEdgesRef = useRef<Edge[]>([]);

    const setDraftSessionSync = useCallback((nextValue: SetStateAction<FlowDraftSession | null>) => {
        const nextSession = typeof nextValue === 'function'
            ? (nextValue as (current: FlowDraftSession | null) => FlowDraftSession | null)(draftSessionRef.current)
            : nextValue;
        if (!nextSession && draftSessionRef.current) invalidateSession();
        draftSessionRef.current = nextSession;
        setDraftSession(nextSession);
        return nextSession;
    }, [invalidateSession]);

    const [sessionBranch, setSessionBranch] = useState<string>(() => (
        groupId ? (getActiveOfflineBranchForRequest(groupId) ?? '') : ''
    ));
    const sessionBranchRef = useRef(sessionBranch);
    const selectSessionBranch = useCallback((branch: string) => {
        sessionBranchRef.current = branch;
        setSessionBranch(branch);
    }, []);
    const sessionKeyString = groupId && activeFlowPath ? `${groupId}::${sessionBranch}::${activeFlowPath}` : 'empty';
    const currentSessionInfoRef = useRef<{ groupId: number | null; flowPath: string | null; branch: string; key: string }>({
        groupId,
        flowPath: activeFlowPath,
        branch: sessionBranch,
        key: sessionKeyString,
    });
    currentSessionInfoRef.current = { groupId, flowPath: activeFlowPath, branch: sessionBranch, key: sessionKeyString };

    useLayoutEffect(() => {
        if (currentGroupIdRef.current === groupId) return;
        currentGroupIdRef.current = groupId;
        invalidateSession();
        flowStatusCacheGenRef.current += 1;
        flowStatusCacheRef.current.clear();
        if (!draftSessionRef.current) selectSessionBranch(groupId ? getActiveOfflineBranchForRequest(groupId) ?? '' : '');
    }, [groupId, invalidateSession, selectSessionBranch]);

    useEffect(() => {
        const onBranchChanged = (event: Event) => {
            const detail = (event as CustomEvent<{ groupId?: number; branch?: string }>).detail;
            if (groupId && detail?.groupId === groupId) {
                invalidateSession();
                // A loaded draft keeps its origin until reset; never relabel its content.
                if (!draftSessionRef.current) selectSessionBranch(detail.branch || getActiveOfflineBranchForRequest(groupId) || '');
            }
        };
        window.addEventListener('wbdata:offline-branch-changed', onBranchChanged);
        return () => window.removeEventListener('wbdata:offline-branch-changed', onBranchChanged);
    }, [groupId, invalidateSession, selectSessionBranch]);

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
    const workingDraftSignature = useMemo(
        () => (draftSession ? buildFlowDocumentSignature(draftSession.workingDraft) : null),
        [draftSession?.workingDraft],
    );
    const baseDraftSignature = useMemo(
        () => (draftSession ? buildFlowDocumentSignature(draftSession.baseDocument) : null),
        [draftSession?.baseDocument],
    );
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
        openNodeEditor,
        setNodeEditorOpen,
        updateNodeEditorContent,
        stageNodeEditorDraft,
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

    const syncCanvasRefsFromDocument = useCallback((document: OfflineFlowDocument) => {
        canvasNodesRef.current = buildCanvasNodesFromFlowDocument(document);
        canvasEdgesRef.current = buildCanvasEdgesFromFlowDocument(document);
    }, []);

    const applyFlowDocumentPayload = useCallback((
        path: string,
        payload: OfflineFlowDocument,
        options?: OpenFlowDocumentOptions,
    ) => {
        invalidateSession();
        const loadedBranch = options?.branch ?? sessionBranchRef.current;
        const preferRecovery = options?.preferRecoverySnapshot ?? true;
        if (!preferRecovery) {
            cancelNodeEditorDraftFlush();
            resetNodeEditorState();
            if (groupId) {
                removeRecoverySnapshot(groupId, path, loadedBranch);
            }
        }
        const snapshot = groupId && preferRecovery
            ? readRecoverySnapshot(groupId, path, loadedBranch)
            : null;
        const nextSession = createFlowDraftSession({
            path,
            serverDocument: payload,
            snapshot,
        });
        sessionGroupRef.current = groupId;
        selectSessionBranch(loadedBranch);
        activeFlowPathRef.current = path;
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
        invalidateSession,
        resetNodeEditorState,
        selectSessionBranch,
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
            writeRecoverySnapshot(groupOverride, sessionToLeave.path, result.snapshot, sessionBranchRef.current);
        } else if (sessionToLeave.conflict) {
            writeRecoverySnapshot(groupOverride, sessionToLeave.path, sessionToLeave.conflict.snapshot, sessionBranchRef.current);
        } else {
            removeRecoverySnapshot(groupOverride, sessionToLeave.path, sessionBranchRef.current);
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
        removeRecoverySnapshot(groupOverride, sessionToDiscard.path, sessionBranchRef.current);
        return result;
    }, [cancelNodeEditorDraftFlush, clearPendingNodeEditorDraft, groupId, pendingNodeEditorDraftRef, setDraftSessionSync]);

    const openFlowDocument = useCallback(async (pathValue: string, options?: OpenFlowDocumentOptions) => {
        if (!groupId) return false;
        const normalizedPath = pathValue.trim();
        if (!normalizedPath) {
            return false;
        }

        const currentSession = draftSessionRef.current;
        const isSwitchingFlow = Boolean(
            !options?.skipLeaveCurrent && currentSession && currentSession.path !== normalizedPath,
        );
        if (isSwitchingFlow && currentSession) {
            if (!options?.force && !options?.canLeaveDirty && hasFlowDraftChanges(currentSession)) {
                return false;
            }
            leaveCurrentFlow(currentSession);
        }

        const branch = options?.branch || getActiveOfflineBranchForRequest(groupId) || 'main';
        const seq = ++flowLoadSeqRef.current;
        const isSameSession = captureSessionGuard();
        const ownsLoad = () => isSameSession() && currentGroupIdRef.current === groupId && seq === flowLoadSeqRef.current;
        const isSameBranch = captureOfflineBranchGuard(groupId);
        const canApply = () => ownsLoad() && isSameBranch() && (getActiveOfflineBranchForRequest(groupId) ?? 'main') === branch;
        setFlowLoading(true);
        try {
            const payload = await getOfflineFlowDocument(groupId, normalizedPath, { branch });
            if (!canApply() || payload.groupId !== groupId || payload.path !== normalizedPath) return false;
            applyFlowDocumentPayload(normalizedPath, payload, { ...options, branch });
            if (isSwitchingFlow) {
                resetExecutionAndSchedule?.();
            }
            void Promise.resolve(loadScheduleSnapshot(normalizedPath)).catch(() => undefined);
            return true;
        } catch (error) {
            if (!canApply()) return false;
            showFeedback({
                tone: 'error',
                title: '任务打开失败',
                detail: getErrorMessage(error, ''),
            });
            return false;
        } finally {
            if (ownsLoad()) setFlowLoading(false);
        }
    }, [
        applyFlowDocumentPayload,
        captureSessionGuard,
        groupId,
        leaveCurrentFlow,
        loadScheduleSnapshot,
        resetExecutionAndSchedule,
        showFeedback,
    ]);

    const resetAfterBranchSwitch = useCallback(() => {
        canvasNodesRef.current = [];
        canvasEdgesRef.current = [];
        activeFlowPathRef.current = null;
        setActiveFlowPath(null);
        if (draftSessionRef.current) setDraftSessionSync(null);
        else invalidateSession();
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
        groupId,
        invalidateSession,
        resetExecutionAndSchedule,
        resetNodeEditorState,
        selectSessionBranch,
        setDraftSessionSync,
    ]);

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

    const persistFlowSession = useCallback(async (sessionForSave: FlowDraftSession, options?: { branch?: string }) => {
        if (!groupId) {
            throw new Error('Missing groupId');
        }
        const requestBody = buildSaveFlowDocumentRequest(groupId, sessionForSave);
        return options?.branch
            ? saveOfflineFlowDocument(requestBody, { branch: options.branch })
            : saveOfflineFlowDocument(requestBody);
    }, [groupId]);

    // 草稿持久化（自动保存与强制 flush 共用）：不做图校验与动作校验，草稿允许中间态；
    // 校验只发生在提交（commitCurrentFlow）与执行前。
    const persistDraft = useCallback(async (options?: { refreshRepo?: boolean; nodeOverride?: PendingNodeOverrideForSave; branch?: string }): Promise<boolean> => {
        if (!groupId || groupId !== sessionGroupRef.current || groupId !== currentGroupIdRef.current
            || !activeFlowPath || activeFlowPath !== activeFlowPathRef.current) return false;
        const branch = options?.branch ?? sessionBranchRef.current;
        if (!branch || branch !== sessionBranchRef.current) return false;
        const prepared = prepareCurrentSessionForSave(options?.nodeOverride);
        if (!prepared) return false;
        const sessionForSave = prepared.sessionForSave;
        const { path } = sessionForSave;
        const isSameSession = captureSessionGuard();
        const seq = ++saveSeqRef.current;
        const ownsSave = () => isSameSession() && seq === saveSeqRef.current;
        setSavingFlow(true);
        setDraftSaveState('saving');
        setDraftSessionSync(sessionForSave);
        try {
            const response = await persistFlowSession(sessionForSave, { branch });
            if (!ownsSave()) return false;
            const current = draftSessionRef.current;
            if (!current || current.baseDocument !== sessionForSave.baseDocument) return false;
            // Changes made during the PUT must survive; only advance their version metadata.
            if (current.workingDraft !== sessionForSave.workingDraft) {
                const dirty = forceOverwriteRebase(current, response);
                setDraftSessionSync(dirty);
                writeRecoverySnapshot(groupId, path, buildRecoverySnapshotFromSession(dirty, Date.now()), branch);
                setDraftSaveState('idle');
                return false;
            }
            const saved = rebaseFlowDraftSession(current, response);
            setDraftSessionSync(saved);
            removeRecoverySnapshot(groupId, path, branch);
            await Promise.allSettled([
                refreshCurrentFlowCommitStatus({ branch }),
                options?.refreshRepo ? refreshRepoStatus({ branch }) : Promise.resolve(),
            ]);
            if (!ownsSave()) return false;
            if (draftSessionRef.current?.workingDraft !== saved.workingDraft) {
                setDraftSaveState('idle');
                return false;
            }
            setDraftSaveState('saved');
            setDraftSavedAt(Date.now());
            setDraftSaveError(null);
            return true;
        } catch (error) {
            if (!ownsSave() || !draftSessionRef.current) return false;
            const pendingSession = draftSessionRef.current;
            writeRecoverySnapshot(groupId, path, buildRecoverySnapshotFromSession(pendingSession, Date.now()), branch);
            if (isSaveConflictError(error)) {
                setSaveConflictState({ path, branch, epoch: sessionEpochRef.current, pendingSession });
                setDraftSaveState('idle');
            } else {
                setDraftSaveState('error');
                setDraftSaveError(getErrorMessage(error, ''));
            }
            return false;
        } finally {
            if (ownsSave()) setSavingFlow(false);
        }
    }, [
        activeFlowPath,
        captureSessionGuard,
        groupId,
        persistFlowSession,
        prepareCurrentSessionForSave,
        refreshCurrentFlowCommitStatus,
        refreshRepoStatus,
        setDraftSessionSync,
    ]);

    const flushDraftNow = useCallback((branch?: string) => persistDraft({ branch }), [persistDraft]);

    const hasUnsavedChanges = useCallback(() => {
        const current = draftSessionRef.current;
        return Boolean(current && hasFlowDraftChanges(current))
            || hasPendingNodeEditorDraftChanges(current, pendingNodeEditorDraftRef.current);
    }, [pendingNodeEditorDraftRef]);

    const flushPendingDraftIfDirty = useCallback(async (): Promise<boolean> => {
        if (!hasUnsavedChanges()) return true;
        return persistDraft();
    }, [hasUnsavedChanges, persistDraft]);

    // 自动保存：工作草稿内容变化后防抖 2s 静默持久化。
    // 节点编辑器打开时不自动保存（避免打字中 flush 打断输入）；保存冲突未裁决前暂停。
    const draftDirtyNow = isDirty;
    useEffect(() => {
        if (!draftDirtyNow || saveConflictState || nodeEditorOpen) {
            return;
        }
        let cancelled = false;
        let timer: ReturnType<typeof setTimeout> | null = null;
        const scheduleCheck = () => {
            timer = setTimeout(() => {
                if (cancelled) return;
                const sessionBranch = sessionBranchRef.current;
                const globalBranch = groupId ? getActiveOfflineBranchForRequest(groupId) ?? 'main' : null;
                if (globalBranch !== sessionBranch) {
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
    }, [draftDirtyNow, workingDraftSignature, saveConflictState, nodeEditorOpen, persistDraft, groupId]);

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
                const saved = await persistDraft({ refreshRepo: false, branch: options?.branch });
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
        removeRecoverySnapshot(groupId, activeFlowPath, sessionBranchRef.current);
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
        if (!saveConflictState || !checkConflict(saveConflictState)) return;
        const isSameSession = captureSessionGuard();
        setSaveConflictPending(true);
        try {
            await openFlowDocument(saveConflictState.path, { preferRecoverySnapshot: false, branch: saveConflictState.branch });
        } finally {
            if (isSameSession()) setSaveConflictPending(false);
        }
    }, [captureSessionGuard, checkConflict, openFlowDocument, saveConflictState]);

    const overwriteSaveConflict = useCallback(async () => {
        if (!groupId || !saveConflictState || !checkConflict(saveConflictState)) return;
        const { path, branch } = saveConflictState;
        if (flowLoading || saveConflictPending) return;
        const isSameSession = captureSessionGuard();
        const seq = ++flowLoadSeqRef.current;
        const isSameBranch = captureOfflineBranchGuard(groupId);
        const current = () => isSameSession() && seq === flowLoadSeqRef.current && checkConflict(saveConflictState) && isSameBranch();
        setSaveConflictPending(true);
        try {
            const latest = await getOfflineFlowDocument(groupId, path, { branch });
            if (!current() || latest.groupId !== groupId || latest.path !== path || !draftSessionRef.current) return;
            const local = draftSessionRef.current;
            const rebased = forceOverwriteRebase(local, latest);
            const response = await persistFlowSession(rebased, { branch });
            if (!current() || draftSessionRef.current !== local) return;
            setDraftSessionSync(rebaseFlowDraftSession(rebased, response));
            removeRecoverySnapshot(groupId, path, branch);
            setSaveConflictState(null);
            await Promise.all([refreshRepoStatus({ branch }), refreshCurrentFlowCommitStatus({ branch })]);
            if (!current()) return;
            showFeedback({ tone: 'success', title: '任务已保存', detail: '' });
        } catch (error) {
            if (!current()) return;
            const detail = isSaveConflictError(error)
                ? '服务器版本再次变化，请确认后重试'
                : getErrorMessage(error, '');
            showFeedback({ tone: 'error', title: '覆盖保存失败', detail });
        } finally {
            if (isSameSession()) setSaveConflictPending(false);
        }
    }, [captureSessionGuard, checkConflict, flowLoading, groupId, persistFlowSession, refreshCurrentFlowCommitStatus, saveConflictPending,
        refreshRepoStatus, saveConflictState, setDraftSessionSync, showFeedback]);

    return {
        captureSessionGuard,
        activeFlowPath,
        setActiveFlowPath,
        flowLoading,
        draftSession,
        setDraftSession: setDraftSessionSync as Dispatch<SetStateAction<FlowDraftSession | null>>,
        nodeEditorOpen,
        nodeEditorContent,
        savingFlow,
        flowCommitDirty,
        flowAhead,
        flowCommitStatusStale,
        sessionBranch,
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

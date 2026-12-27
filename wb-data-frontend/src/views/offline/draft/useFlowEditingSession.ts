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
    refreshRepoStatus: () => Promise<void>;
    resetExecutionAndSchedule?: () => void;
}

export interface OpenFlowDocumentOptions {
    preferRecoverySnapshot?: boolean;
    force?: boolean;
    canLeaveDirty?: boolean;
    skipLeaveCurrent?: boolean;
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
    const groupActionVersionRef = useRef(0);
    const draftSessionRef = useRef<FlowDraftSession | null>(null);
    const activeFlowPathRef = useRef<string | null>(null);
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
        flowStatusCacheGenRef.current += 1;
        flowStatusCacheRef.current.clear();
    }

    const [sessionBranch, setSessionBranch] = useState<string>(() => (
        groupId ? (getActiveOfflineBranchForRequest(groupId) ?? '') : ''
    ));
    const sessionBranchRef = useRef(sessionBranch);
    sessionBranchRef.current = sessionBranch;
    const sessionKeyString = groupId && activeFlowPath ? `${groupId}::${sessionBranch}::${activeFlowPath}` : 'empty';
    const currentSessionInfoRef = useRef<{ groupId: number | null; flowPath: string | null; branch: string; key: string }>({
        groupId,
        flowPath: activeFlowPath,
        branch: sessionBranch,
        key: sessionKeyString,
    });
    currentSessionInfoRef.current = { groupId, flowPath: activeFlowPath, branch: sessionBranch, key: sessionKeyString };

    const prevGroupForSessionBranchRef = useRef(groupId);
    useLayoutEffect(() => {
        const storeBranch = groupId ? (getActiveOfflineBranchForRequest(groupId) ?? '') : '';
        if (prevGroupForSessionBranchRef.current !== groupId) {
            prevGroupForSessionBranchRef.current = groupId;
            setSessionBranch(storeBranch);
        } else if (!sessionBranch && storeBranch) {
            setSessionBranch(storeBranch);
        }
    }, [groupId, sessionBranch]);

    useEffect(() => {
        const onBranchChanged = (event: Event) => {
            const detail = (event as CustomEvent<{ groupId?: number; branch?: string }>).detail;
            if (groupId && detail?.groupId === groupId) {
                setSessionBranch(detail.branch || getActiveOfflineBranchForRequest(groupId) || '');
            }
        };
        window.addEventListener('wbdata:offline-branch-changed', onBranchChanged);
        return () => window.removeEventListener('wbdata:offline-branch-changed', onBranchChanged);
    }, [groupId]);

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
        const loadedBranch = groupId ? (getActiveOfflineBranchForRequest(groupId) ?? '') : '';
        sessionBranchRef.current = loadedBranch;
        setSessionBranch(loadedBranch);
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
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        const normalizedPath = pathValue.trim();
        let didApplyFlowDocument = false;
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

        setFlowLoading(true);
        try {
            const payload = await getOfflineFlowDocument(groupId, normalizedPath);
            if (!isCurrentGroupAction()) return false;
            applyFlowDocumentPayload(normalizedPath, payload, options);
            didApplyFlowDocument = true;
            if (isSwitchingFlow) {
                resetExecutionAndSchedule?.();
            }
            void Promise.resolve(loadScheduleSnapshot(normalizedPath)).catch(() => undefined);
            return true;
        } catch (error) {
            if (!isCurrentGroupAction()) return false;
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
            if (isCurrentGroupAction()) {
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
        canvasNodesRef.current = [];
        canvasEdgesRef.current = [];
        setActiveFlowPath(null);
        setFlowLoading(false);
        setDraftSessionSync(null);
        resetNodeEditorState();
        setSavingFlow(false);
        flowStatusCacheGenRef.current += 1;
        flowStatusCacheRef.current.clear();
        setFlowCommitDirty(false);
        setFlowAhead(false);
        setFlowCommitStatusStale(false);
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
        if (!groupId || !activeFlowPath) return false;
        const prepared = prepareCurrentSessionForSave(options?.nodeOverride);
        if (!prepared) return false;
        const sessionForSave = prepared.sessionForSave;
        const savingFlowPath = sessionForSave.path;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);

        // Writes from a loaded draft session default to the branch this session belongs to, never bare localStorage.
        const writeBranch = options?.branch ?? sessionBranchRef.current ?? (groupId ? getActiveOfflineBranchForRequest(groupId) ?? undefined : undefined);
        setSavingFlow(true);
        setDraftSaveState('saving');
        try {
            setDraftSessionSync(sessionForSave);

            const response = await persistFlowSession(
                sessionForSave,
                writeBranch ? { branch: writeBranch } : undefined,
            );
            const nextSession = rebaseFlowDraftSession(sessionForSave, response);
            removeRecoverySnapshot(groupId, sessionForSave.path);

            if (!isCurrentGroupAction()) return false;

            if (activeFlowPathRef.current === savingFlowPath) {
                setDraftSessionSync(nextSession);
                await Promise.allSettled([
                    refreshCurrentFlowCommitStatus(writeBranch ? { branch: writeBranch } : undefined),
                    options?.refreshRepo ? refreshRepoStatus() : Promise.resolve(),
                ]);
                setDraftSaveState('saved');
                setDraftSavedAt(Date.now());
                setDraftSaveError(null);
            }
            return true;
        } catch (error) {
            if (!isCurrentGroupAction()) return false;

            if (isSaveConflictError(error)) {
                writeRecoverySnapshot(groupId, sessionForSave.path, buildRecoverySnapshotFromSession(sessionForSave, Date.now()));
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
        } finally {
            if (isCurrentGroupAction() && activeFlowPathRef.current === savingFlowPath) {
                setSavingFlow(false);
            }
        }
    }, [
        activeFlowPath,
        captureGroupActionGuard,
        groupId,
        persistFlowSession,
        prepareCurrentSessionForSave,
        refreshCurrentFlowCommitStatus,
        refreshRepoStatus,
        setDraftSessionSync,
    ]);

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
                const globalBranch = groupId ? getActiveOfflineBranchForRequest(groupId) : null;
                if (globalBranch && sessionBranch && globalBranch !== sessionBranch) {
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
        const startBranch = options?.branch ?? getActiveOfflineBranchForRequest(groupId) ?? '';
        const isSessionContextSame = () => currentGroupIdRef.current === startGroupId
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
            if (options?.branch !== undefined) {
                commitOptions.branch = options.branch;
            }
            const result = Object.keys(commitOptions).length > 0
                ? await commitOfflineCurrentFlow(groupId, activeFlowPath, message, commitOptions)
                : await commitOfflineCurrentFlow(groupId, activeFlowPath, message);
            if (result.success) {
                // Single refresh scheduling source: session refreshes itself only for direct callers
                // without suppressFeedback; workflow refreshes once when suppressFeedback=true.
                if (!options?.suppressFeedback && isSessionContextSame()) {
                    try {
                        void Promise.allSettled([
                            refreshRepoStatus(),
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
            if (options?.suppressFeedback) {
                try { options.onError?.(error); } catch { /* ignore consumer callback throw */ }
            } else {
                showFeedback({ tone: 'error', title: '当前任务提交失败', detail: getErrorMessage(error, '') });
            }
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

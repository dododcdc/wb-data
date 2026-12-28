import { useCallback, useEffect, useRef } from 'react';
import type { FlowDraftSession } from './draft/flowDraftController';
import type { OpenFlowDocumentOptions } from './draft/useFlowEditingSession';

interface GroupLifecycleParams {
    groupId: number | null;
    leaveCurrentFlow: (session?: FlowDraftSession | null, groupOverride?: number | null) => void;
    resetActiveFlow: () => void;
    resetBranchList: () => void;
    resetBranchSwitchState: () => void;
    refreshWorkspace: () => Promise<void>;
}

interface BranchEventParams {
    groupId: number | null;
    resetActiveFlow: () => void;
    resetBranchList: () => void;
    resetBranchSwitchState: () => void;
    refreshWorkspace: () => Promise<void>;
}

export interface ConsumedFlowPathMarker {
    groupId: number | null;
    branch: string;
    path: string;
}

interface UrlRestoreParams {
    groupId: number | null;
    repoTree: unknown;
    searchParams: URLSearchParams;
    openFlowDocument: (path: string, options?: OpenFlowDocumentOptions) => Promise<boolean>;
    consumedFlowPathRef?: { current: ConsumedFlowPathMarker | null };
}

export function buildRenamedFlowSearchParams(
    current: URLSearchParams,
    oldPath: string,
    newPath: string,
): URLSearchParams | null {
    if (current.get('flowPath') !== oldPath && current.get('flow') !== oldPath) return null;
    const next = new URLSearchParams(current);
    if (next.get('flowPath') === oldPath) next.set('flowPath', newPath);
    if (next.get('flow') === oldPath) next.set('flow', newPath);
    return next;
}

export function useRenamedFlowUrlSync(params: {
    groupId: number | null;
    searchParams: URLSearchParams;
    setSearchParams: (next: URLSearchParams, options?: { replace?: boolean }) => void;
}) {
    const { groupId, searchParams, setSearchParams } = params;
    const searchParamsRef = useRef(searchParams);
    searchParamsRef.current = searchParams;
    const consumedFlowPathRef = useRef<ConsumedFlowPathMarker | null>(null);

    const handleFlowPathRenamed = useCallback((oldPath: string, newPath: string) => {
        if (oldPath === newPath) return;
        const next = buildRenamedFlowSearchParams(searchParamsRef.current, oldPath, newPath);
        if (!next) return;
        if (searchParamsRef.current.get('flowPath') === oldPath) {
            consumedFlowPathRef.current = {
                groupId,
                branch: searchParamsRef.current.get('branch')?.trim() ?? '',
                path: newPath,
            };
        }
        setSearchParams(next, { replace: true });
    }, [groupId, setSearchParams]);

    return { handleFlowPathRenamed, consumedFlowPathRef };
}

interface BeforeUnloadLeaveParams {
    groupId: number | null;
    draftSession: FlowDraftSession | null;
    leaveCurrentFlow: () => void;
}

interface NewFlowShortcutParams {
    newFlowDialogOpen: boolean;
    nodeEditorOpen: boolean;
    executionDialogOpen: boolean;
    executionContextDialogOpen: boolean;
    scheduleDialogOpen: boolean;
    parameterDialogOpen: boolean;
    dependencyDialogOpen: boolean;
    openRootNewFlowDialog: () => void;
}

export function useOfflineWorkbenchGroupLifecycle(params: GroupLifecycleParams) {
    const {
        groupId,
        leaveCurrentFlow,
        resetActiveFlow,
        resetBranchList,
        resetBranchSwitchState,
        refreshWorkspace,
    } = params;
    const previousGroupIdRef = useRef<number | null>(groupId);

    useEffect(() => {
        const previousGroupId = previousGroupIdRef.current;
        if (previousGroupId !== null && previousGroupId !== groupId) {
            leaveCurrentFlow(undefined, previousGroupId);
        }
        previousGroupIdRef.current = groupId;

        resetActiveFlow();
        resetBranchList();
        resetBranchSwitchState();

        if (!groupId) return;
        void refreshWorkspace();
    }, [groupId, leaveCurrentFlow, refreshWorkspace, resetActiveFlow, resetBranchList, resetBranchSwitchState]);
}

export function useOfflineWorkbenchBranchEvent(params: BranchEventParams) {
    const {
        groupId,
        resetActiveFlow,
        resetBranchList,
        resetBranchSwitchState,
        refreshWorkspace,
    } = params;

    useEffect(() => {
        const handleBranchChanged = (event: Event) => {
            const detail = (event as CustomEvent<{ groupId?: number; source?: string }>).detail;
            if (!groupId || detail?.groupId !== groupId) return;
            if (detail?.source === 'workbench') return;

            resetBranchList();
            resetBranchSwitchState();
            resetActiveFlow();
            void refreshWorkspace();
        };

        window.addEventListener('wbdata:offline-branch-changed', handleBranchChanged);
        return () => window.removeEventListener('wbdata:offline-branch-changed', handleBranchChanged);
    }, [groupId, refreshWorkspace, resetActiveFlow, resetBranchList, resetBranchSwitchState]);
}

export function useOfflineWorkbenchUrlRestore(params: UrlRestoreParams) {
    const {
        groupId,
        repoTree,
        searchParams,
        openFlowDocument,
        consumedFlowPathRef,
    } = params;
    const restoredKeyRef = useRef<string | null>(null);

    useEffect(() => {
        if (!groupId || !repoTree) return;
        const flowPath = searchParams.get('flowPath')?.trim();
        if (!flowPath) return;
        const branch = searchParams.get('branch')?.trim() ?? '';
        const restoreKey = `${groupId}:${branch}:${flowPath}`;
        if (restoredKeyRef.current === restoreKey) return;
        restoredKeyRef.current = restoreKey;
        const consumed = consumedFlowPathRef?.current;
        if (consumed) {
            consumedFlowPathRef!.current = null;
            if (consumed.groupId === groupId && consumed.branch === branch && consumed.path === flowPath) {
                return;
            }
        }
        void openFlowDocument(flowPath, { force: true });
    }, [groupId, repoTree, searchParams, openFlowDocument, consumedFlowPathRef]);
}

export function useOfflineWorkbenchBeforeUnloadLeave(params: BeforeUnloadLeaveParams) {
    const {
        groupId,
        draftSession,
        leaveCurrentFlow,
    } = params;

    useEffect(() => {
        if (!groupId || !draftSession) return;
        const handleBeforeUnload = () => {
            leaveCurrentFlow();
        };
        window.addEventListener('beforeunload', handleBeforeUnload);
        return () => window.removeEventListener('beforeunload', handleBeforeUnload);
    }, [draftSession, groupId, leaveCurrentFlow]);
}

export function useOfflineWorkbenchNewFlowShortcut(params: NewFlowShortcutParams) {
    const {
        newFlowDialogOpen,
        nodeEditorOpen,
        executionDialogOpen,
        executionContextDialogOpen,
        scheduleDialogOpen,
        parameterDialogOpen,
        dependencyDialogOpen,
        openRootNewFlowDialog,
    } = params;

    useEffect(() => {
        const handleKeyDown = (event: KeyboardEvent) => {
            if ((event.metaKey || event.ctrlKey) && event.key === 'n') {
                event.preventDefault();
                if (!newFlowDialogOpen && !nodeEditorOpen && !executionDialogOpen && !executionContextDialogOpen && !scheduleDialogOpen && !parameterDialogOpen && !dependencyDialogOpen) {
                    openRootNewFlowDialog();
                }
            }
        };
        window.addEventListener('keydown', handleKeyDown);
        return () => window.removeEventListener('keydown', handleKeyDown);
    }, [newFlowDialogOpen, nodeEditorOpen, executionDialogOpen, executionContextDialogOpen, scheduleDialogOpen, parameterDialogOpen, dependencyDialogOpen, openRootNewFlowDialog]);
}

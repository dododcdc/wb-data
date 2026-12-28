import { act, renderHook } from '@testing-library/react';
import { useRef } from 'react';
import { describe, expect, it, vi } from 'vitest';
import type { FlowDraftSession } from './draft/flowDraftController';
import {
    buildRenamedFlowSearchParams,
    useOfflineWorkbenchBeforeUnloadLeave,
    useOfflineWorkbenchBranchEvent,
    useOfflineWorkbenchGroupLifecycle,
    useOfflineWorkbenchNewFlowShortcut,
    useOfflineWorkbenchUrlRestore,
    type ConsumedFlowPathMarker,
} from './OfflineWorkbenchLifecycle';

function makeDraftSession(): FlowDraftSession {
    const document = {
        groupId: 1,
        path: '_flows/example/flow.yaml',
        flowId: 'example',
        namespace: 'team.example',
        documentHash: 'hash',
        documentUpdatedAt: 1,
        stages: [],
        edges: [],
        layout: {},
    };
    return {
        path: document.path,
        baseDocument: document,
        workingDraft: document,
        selectedNodeId: null,
        selectedTaskIds: [],
        conflict: null,
    };
}

describe('OfflineWorkbenchLifecycle', () => {
    it('leaves the previous group and refreshes workspace when group changes', () => {
        const calls: string[] = [];
        const leaveCurrentFlow = vi.fn((_session, groupId) => calls.push(`leave:${groupId}`));
        const resetActiveFlow = vi.fn(() => calls.push('reset-active-flow'));
        const resetBranchList = vi.fn(() => calls.push('reset-branch-list'));
        const resetBranchSwitchState = vi.fn(() => calls.push('reset-branch-switch'));
        const refreshWorkspace = vi.fn(() => {
            calls.push('refresh');
            return Promise.resolve();
        });

        const { rerender } = renderHook(
            ({ groupId }) => useOfflineWorkbenchGroupLifecycle({
                groupId,
                leaveCurrentFlow,
                resetActiveFlow,
                resetBranchList,
                resetBranchSwitchState,
                refreshWorkspace,
            }),
            { initialProps: { groupId: 1 as number | null } },
        );
        calls.length = 0;

        rerender({ groupId: 2 });

        expect(calls).toEqual([
            'leave:1',
            'reset-active-flow',
            'reset-branch-list',
            'reset-branch-switch',
            'refresh',
        ]);
    });

    it('handles external branch changed events for the current group only', () => {
        const resetActiveFlow = vi.fn();
        const resetBranchList = vi.fn();
        const resetBranchSwitchState = vi.fn();
        const refreshWorkspace = vi.fn().mockResolvedValue(undefined);
        renderHook(() => useOfflineWorkbenchBranchEvent({
            groupId: 1,
            resetActiveFlow,
            resetBranchList,
            resetBranchSwitchState,
            refreshWorkspace,
        }));

        act(() => {
            window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', {
                detail: { groupId: 2, source: 'external' },
            }));
            window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', {
                detail: { groupId: 1, source: 'workbench' },
            }));
            window.dispatchEvent(new CustomEvent('wbdata:offline-branch-changed', {
                detail: { groupId: 1, source: 'settings' },
            }));
        });

        expect(resetBranchList).toHaveBeenCalledTimes(1);
        expect(resetBranchSwitchState).toHaveBeenCalledTimes(1);
        expect(resetActiveFlow).toHaveBeenCalledTimes(1);
        expect(refreshWorkspace).toHaveBeenCalledTimes(1);
    });

    it('restores the URL flowPath once per key and re-restores when flowPath or branch changes', () => {
        const openFlowDocument = vi.fn().mockResolvedValue(true);
        const { rerender } = renderHook(
            ({ repoTree, searchParams }) => useOfflineWorkbenchUrlRestore({
                groupId: 1,
                repoTree,
                searchParams,
                openFlowDocument,
            }),
            {
                initialProps: {
                    repoTree: null as object | null,
                    searchParams: new URLSearchParams('flowPath=_flows/example/flow.yaml&branch=main'),
                },
            },
        );

        rerender({
            repoTree: { root: { id: 'root' } },
            searchParams: new URLSearchParams('flowPath=_flows/example/flow.yaml&branch=main'),
        });
        rerender({
            repoTree: { root: { id: 'root' } },
            searchParams: new URLSearchParams('flowPath=_flows/example/flow.yaml&branch=main'),
        });

        expect(openFlowDocument).toHaveBeenCalledTimes(1);
        expect(openFlowDocument).toHaveBeenCalledWith('_flows/example/flow.yaml', { force: true });

        rerender({
            repoTree: { root: { id: 'root' } },
            searchParams: new URLSearchParams('flowPath=_flows/other/flow.yaml&branch=feature/dev'),
        });

        expect(openFlowDocument).toHaveBeenCalledTimes(2);
        expect(openFlowDocument).toHaveBeenLastCalledWith('_flows/other/flow.yaml', { force: true });
    });

    it('buildRenamedFlowSearchParams 只在参数值确实等于旧路径时生成替换参数，否则返回 null', () => {
        const matching = buildRenamedFlowSearchParams(
            new URLSearchParams('flowPath=_flows%2Fa%2Fflow.yaml&foo=bar&flow=_flows%2Fa%2Fflow.yaml'),
            '_flows/a/flow.yaml',
            '_flows/b/flow.yaml',
        );
        expect(matching).not.toBeNull();
        expect(matching!.get('flowPath')).toBe('_flows/b/flow.yaml');
        expect(matching!.get('flow')).toBe('_flows/b/flow.yaml');
        expect(matching!.get('foo')).toBe('bar');

        expect(buildRenamedFlowSearchParams(
            new URLSearchParams('flowPath=_flows%2Fc%2Fflow.yaml&foo=bar'),
            '_flows/a/flow.yaml',
            '_flows/b/flow.yaml',
        )).toBeNull();
        expect(buildRenamedFlowSearchParams(
            new URLSearchParams('foo=bar'),
            '_flows/a/flow.yaml',
            '_flows/b/flow.yaml',
        )).toBeNull();
    });

    it('URL restore 对已消费的内部改名 flowPath 跳过重复打开，但外部新 flowPath 仍正常恢复', () => {
        const openFlowDocument = vi.fn().mockResolvedValue(true);
        const { result, rerender } = renderHook(
            ({ searchParams }) => {
                const consumedRef = useRef<ConsumedFlowPathMarker | null>({
                    groupId: 1,
                    branch: 'feature/x',
                    path: '_flows/b/flow.yaml',
                });
                useOfflineWorkbenchUrlRestore({
                    groupId: 1,
                    repoTree: { ready: true },
                    searchParams,
                    openFlowDocument,
                    consumedFlowPathRef: consumedRef,
                });
                return consumedRef;
            },
            {
                initialProps: {
                    searchParams: new URLSearchParams('flowPath=_flows%2Fb%2Fflow.yaml&branch=feature/x'),
                },
            },
        );

        expect(openFlowDocument).not.toHaveBeenCalled();
        expect(result.current.current).toBeNull();

        rerender({
            searchParams: new URLSearchParams('flowPath=_flows%2Fc%2Fflow.yaml&branch=feature/x'),
        });
        expect(openFlowDocument).toHaveBeenCalledTimes(1);
        expect(openFlowDocument).toHaveBeenCalledWith('_flows/c/flow.yaml', { force: true });
    });

    it('leaves the current flow on beforeunload when a draft is open', () => {
        const leaveCurrentFlow = vi.fn();
        const { unmount } = renderHook(() => useOfflineWorkbenchBeforeUnloadLeave({
            groupId: 1,
            draftSession: makeDraftSession(),
            leaveCurrentFlow,
        }));

        act(() => {
            window.dispatchEvent(new Event('beforeunload'));
        });

        expect(leaveCurrentFlow).toHaveBeenCalledTimes(1);
        unmount();
    });

    it('opens the new Flow dialog on Ctrl/Cmd+N only when dialogs are closed', () => {
        const openRootNewFlowDialog = vi.fn();
        const { rerender } = renderHook(
            ({ nodeEditorOpen, dependencyDialogOpen }) => useOfflineWorkbenchNewFlowShortcut({
                newFlowDialogOpen: false,
                nodeEditorOpen,
                executionDialogOpen: false,
                executionContextDialogOpen: false,
                scheduleDialogOpen: false,
                parameterDialogOpen: false,
                dependencyDialogOpen,
                openRootNewFlowDialog,
            }),
            { initialProps: { nodeEditorOpen: false, dependencyDialogOpen: false } },
        );

        act(() => {
            window.dispatchEvent(new KeyboardEvent('keydown', { key: 'n', ctrlKey: true }));
        });
        rerender({ nodeEditorOpen: true, dependencyDialogOpen: false });
        act(() => {
            window.dispatchEvent(new KeyboardEvent('keydown', { key: 'n', ctrlKey: true }));
        });
        rerender({ nodeEditorOpen: false, dependencyDialogOpen: true });
        act(() => {
            window.dispatchEvent(new KeyboardEvent('keydown', { key: 'n', metaKey: true }));
        });

        expect(openRootNewFlowDialog).toHaveBeenCalledTimes(1);
    });
});

import { act, renderHook } from '@testing-library/react';
import { AxiosError } from 'axios';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { useOfflineTreeMutations } from './useOfflineTreeMutations';
import type { FlowDraftSession } from '../draft/flowDraftController';
import {
    readRecoverySnapshot,
    removeRecoverySnapshot,
    writeRecoverySnapshot,
    type RecoverySnapshot,
} from '../draft/recoverySnapshotStore';
import {
    FLOW_NAME_INVALID_MESSAGE,
    FLOW_NAME_TOO_LONG_MESSAGE,
} from './flowNameValidation';
import type { OfflineFlowDocument } from '../../../api/offline';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        createOfflineFolder: vi.fn(),
        deleteOfflineFlow: vi.fn(),
        deleteOfflineFolder: vi.fn(),
        moveOfflineFlow: vi.fn(),
        moveOfflineFolder: vi.fn(),
        saveOfflineFlowDocument: vi.fn(),
    };
});

function makeDocument(path = '_flows/jack/test/flow.yaml'): OfflineFlowDocument {
    return {
        groupId: 1,
        path,
        flowId: 'test',
        namespace: 'g1-main',
        documentHash: 'hash',
        documentUpdatedAt: 1,
        stages: [],
        edges: [],
        layout: {},
    };
}

function makeSession(path = '_flows/jack/test/flow.yaml'): FlowDraftSession {
    const document = makeDocument(path);
    return {
        path,
        baseDocument: document,
        workingDraft: document,
        selectedNodeId: null,
        selectedTaskIds: [],
        conflict: null,
    };
}

function makeRecoverySnapshot(path: string): RecoverySnapshot {
    return {
        document: makeDocument(path),
        baseDocumentHash: 'hash',
        baseDocumentUpdatedAt: 1,
        selectedNodeId: null,
        selectedTaskIds: [],
        updatedAt: 1,
    };
}

function makeBackendError(message: string) {
    return Object.assign(new AxiosError('Request failed with status code 400'), {
        response: { status: 400, data: { message } },
    });
}

function renderTreeMutations(overrides: Partial<Parameters<typeof useOfflineTreeMutations>[0]> = {}) {
    const params = {
        groupId: 1,
        activeFlowPath: '_flows/jack/test/flow.yaml',
        draftSession: makeSession(),
        refreshRepoTree: vi.fn().mockResolvedValue(undefined),
        openFlowDocument: vi.fn().mockResolvedValue(true),
        leaveCurrentFlow: vi.fn(),
        setActiveFlowPath: vi.fn(),
        setDraftSession: vi.fn(),
        showFeedback: vi.fn(),
        resolveTreeNode: () => null,
        ...overrides,
    };

    return {
        params,
        ...renderHook(() => useOfflineTreeMutations(params)),
    };
}

describe('useOfflineTreeMutations', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('creates a Flow at the selected parent path and opens it', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument('_flows/jack/new_flow/flow.yaml'));
        const { result, params } = renderTreeMutations();

        act(() => {
            result.current.setNewFlowParentPath('jack');
            result.current.setNewFlowName('new_flow');
        });
        await act(async () => {
            await result.current.handleCreateFlow();
        });

        expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
            groupId: 1,
            path: '_flows/jack/new_flow/flow.yaml',
            stages: [],
            edges: [],
            layout: {},
        }));
        expect(params.refreshRepoTree).toHaveBeenCalled();
        expect(params.openFlowDocument).toHaveBeenCalledWith('_flows/jack/new_flow/flow.yaml');
        expect(params.showFeedback).toHaveBeenCalledWith({ tone: 'success', title: '任务创建成功', detail: '' });
    });

    it('creates a Flow preserving the default runtime timezone', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument('_flows/jack/new_flow/flow.yaml'));
        const { result } = renderTreeMutations({ defaultTimezone: 'Asia/Kolkata' });

        act(() => {
            result.current.setNewFlowParentPath('jack');
            result.current.setNewFlowName('new_flow');
        });
        await act(async () => {
            await result.current.handleCreateFlow();
        });

        expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
            groupId: 1,
            path: '_flows/jack/new_flow/flow.yaml',
            runtimeTimezone: 'Asia/Kolkata',
        }));
    });

    it('creates a Flow with explicitly selected runtime timezone', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument('_flows/jack/new_flow/flow.yaml'));
        const { result } = renderTreeMutations({ defaultTimezone: 'Asia/Kolkata' });

        act(() => {
            result.current.setNewFlowParentPath('jack');
            result.current.setNewFlowName('new_flow');
            result.current.setNewFlowTimezone('America/New_York');
        });
        await act(async () => {
            await result.current.handleCreateFlow();
        });

        expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
            groupId: 1,
            path: '_flows/jack/new_flow/flow.yaml',
            runtimeTimezone: 'America/New_York',
        }));
    });

    it('creates with the selected cross-group policy and resets the next dialog to ALLOW', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument());
        const { result } = renderTreeMutations();
        expect(result.current.newFlowCrossGroupDependency).toBe('ALLOW');
        act(() => {
            result.current.setNewFlowName('private_flow');
            result.current.setNewFlowCrossGroupDependency('DENY');
        });
        await act(async () => { await result.current.handleCreateFlow(); });
        expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
            dependencyConfig: { dependencies: [], failurePolicy: 'CONTINUE', crossGroupDependency: 'DENY' },
        }));
        act(() => { result.current.openRootNewFlowDialog(); });
        expect(result.current.newFlowCrossGroupDependency).toBe('ALLOW');
    });

    it('defaults new flow owner to currentUserId and allows overriding before create', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument('_flows/custom/owned/flow.yaml'));
        const { result } = renderTreeMutations({ currentUserId: 9 });

        expect(result.current.newFlowOwnerUserId).toBe(9);
        act(() => {
            result.current.setNewFlowParentPath('custom');
            result.current.setNewFlowName('owned');
            result.current.setNewFlowOwnerUserId(15);
        });
        await act(async () => {
            await result.current.handleCreateFlow();
        });

        expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
            path: '_flows/custom/owned/flow.yaml',
            ownerUserId: 15,
        }));

        act(() => { result.current.openRootNewFlowDialog(); });
        expect(result.current.newFlowOwnerUserId).toBe(9);
    });

    it('keeps a blocked deletion open and preserves the active draft', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.deleteOfflineFlow).mockRejectedValue(new Error('存在下游任务依赖，请先解除依赖'));
        const { result, params } = renderTreeMutations();
        act(() => result.current.openDeleteFlowDialogFromContext({
            id: 'test', name: 'test', path: '_flows/jack/test/flow.yaml', kind: 'FLOW', children: [],
            scheduleState: 'NONE', schedulePeriod: null, dependencyCount: 0,
        }));
        await act(async () => { await result.current.handleDeleteFlow(); });
        expect(result.current.deleteFlowDialogOpen).toBe(true);
        expect(result.current.deleteFlowError).toContain('请先解除依赖');
        expect(params.setDraftSession).not.toHaveBeenCalled();
        expect(params.refreshRepoTree).not.toHaveBeenCalled();
    });

    it('clears the active Flow when deleting it', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.deleteOfflineFlow).mockResolvedValue(undefined as never);
        const { result, params } = renderTreeMutations();

        act(() => {
            result.current.openDeleteFlowDialogFromContext({
                id: 'flow-test',
                name: 'test',
                path: '_flows/jack/test/flow.yaml',
                kind: 'FLOW',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            });
        });
        await act(async () => {
            await result.current.handleDeleteFlow();
        });

        expect(offlineApi.deleteOfflineFlow).toHaveBeenCalledWith(1, '_flows/jack/test/flow.yaml');
        expect(params.setActiveFlowPath).toHaveBeenCalledWith(null);
        expect(params.setDraftSession).toHaveBeenCalledWith(null);
        expect(params.refreshRepoTree).toHaveBeenCalled();
    });

    it('uses the selected nested Flow name in rename and delete dialogs', () => {
        const { result } = renderTreeMutations();
        const flowNode = {
            id: 'flow-test11',
            name: 'test11',
            path: '_flows/jack/test11/flow.yaml',
            kind: 'FLOW' as const,
            children: [],
            scheduleState: 'NONE' as const,
            schedulePeriod: null,
            dependencyCount: 0,
        };

        act(() => {
            result.current.openRenameFlowDialogFromContext(flowNode);
        });

        expect(result.current.renameFlowOriginalName).toBe('test11');
        expect(result.current.renameFlowName).toBe('test11');

        act(() => {
            result.current.openDeleteFlowDialogFromContext(flowNode);
        });

        expect(result.current.deleteFlowName).toBe('test11');
    });

    it('renames a nested active Flow without moving it to the repository root', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.moveOfflineFlow).mockResolvedValue(undefined as never);
        const { result, params } = renderTreeMutations({
            activeFlowPath: '_flows/jack/test11/flow.yaml',
            draftSession: makeSession('_flows/jack/test11/flow.yaml'),
        });

        act(() => {
            result.current.openRenameFlowDialogFromContext({
                id: 'flow-test11',
                name: 'test11',
                path: '_flows/jack/test11/flow.yaml',
                kind: 'FLOW',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            });
            result.current.setRenameFlowName('test11_new');
        });
        await act(async () => {
            await result.current.handleRenameFlow();
        });

        expect(offlineApi.moveOfflineFlow).toHaveBeenCalledWith(1, '_flows/jack/test11/flow.yaml', '_flows/jack/test11_new/flow.yaml');
        expect(params.setActiveFlowPath).toHaveBeenCalledWith('_flows/jack/test11_new/flow.yaml');
        expect(params.openFlowDocument).toHaveBeenCalledWith('_flows/jack/test11_new/flow.yaml', {
            preferRecoverySnapshot: false,
            force: true,
            canLeaveDirty: true,
        });
    });

    it.each(['用户日汇总统计', '.bad', 'a'.repeat(101)])(
        'rejects the invalid task name %s before creating anything',
        async (invalidName) => {
            const offlineApi = await import('../../../api/offline');
            vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument());
            const { result } = renderTreeMutations();

            act(() => {
                result.current.openRootNewFlowDialog();
                result.current.setNewFlowName(invalidName);
            });
            await act(async () => {
                await result.current.handleCreateFlow();
            });

            expect(offlineApi.saveOfflineFlowDocument).not.toHaveBeenCalled();
            expect(result.current.newFlowDialogOpen).toBe(true);
            expect(result.current.newFlowError).toBe(
                invalidName.length > 100 ? FLOW_NAME_TOO_LONG_MESSAGE : FLOW_NAME_INVALID_MESSAGE,
            );

            act(() => {
                result.current.setNewFlowName('daily_user_stats');
            });
            expect(result.current.newFlowError).toBe('');

            await act(async () => {
                await result.current.handleCreateFlow();
            });
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalled();
        },
    );

    it('keeps the create dialog open and shows the backend message when creating fails', async () => {
        const offlineApi = await import('../../../api/offline');
        const backendMessage = '任务名称需以字母或数字开头，仅包含字母、数字、点、下划线和短横线';
        vi.mocked(offlineApi.saveOfflineFlowDocument).mockRejectedValue(makeBackendError(backendMessage));
        const { result } = renderTreeMutations();

        act(() => {
            result.current.openRootNewFlowDialog();
            result.current.setNewFlowName('daily_user_stats');
        });
        await act(async () => {
            await result.current.handleCreateFlow();
        });

        expect(result.current.newFlowDialogOpen).toBe(true);
        expect(result.current.newFlowName).toBe('daily_user_stats');
        expect(result.current.newFlowError).toBe(backendMessage);
    });

    it.each(['用户日汇总统计', '.bad', 'a'.repeat(101)])(
        'rejects the invalid rename name %s before moving the flow',
        async (invalidName) => {
            const offlineApi = await import('../../../api/offline');
            vi.mocked(offlineApi.moveOfflineFlow).mockResolvedValue(undefined as never);
            const { result } = renderTreeMutations();

            act(() => {
                result.current.openRenameFlowDialogFromContext({
                    id: 'flow-test11',
                    name: 'test11',
                    path: '_flows/jack/test11/flow.yaml',
                    kind: 'FLOW',
                    children: [],
                    scheduleState: 'NONE',
                    schedulePeriod: null,
                    dependencyCount: 0,
                });
                result.current.setRenameFlowName(invalidName);
            });
            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(offlineApi.moveOfflineFlow).not.toHaveBeenCalled();
            expect(result.current.renameFlowDialogOpen).toBe(true);
            expect(result.current.renameFlowError).toBe(
                invalidName.length > 100 ? FLOW_NAME_TOO_LONG_MESSAGE : FLOW_NAME_INVALID_MESSAGE,
            );
        },
    );

    it('keeps the rename dialog open and shows the backend message when renaming fails', async () => {
        const offlineApi = await import('../../../api/offline');
        const backendMessage = '重命名任务失败：目标目录已存在';
        vi.mocked(offlineApi.moveOfflineFlow).mockRejectedValue(makeBackendError(backendMessage));
        const { result } = renderTreeMutations();

        act(() => {
            result.current.openRenameFlowDialogFromContext({
                id: 'flow-test11',
                name: 'test11',
                path: '_flows/jack/test11/flow.yaml',
                kind: 'FLOW',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            });
            result.current.setRenameFlowName('daily_user_stats');
        });
        await act(async () => {
            await result.current.handleRenameFlow();
        });

        expect(result.current.renameFlowDialogOpen).toBe(true);
        expect(result.current.renameFlowName).toBe('daily_user_stats');
        expect(result.current.renameFlowError).toBe(backendMessage);
    });

    it('flushes the pending draft before moving the active flow and reopens it at the new path', async () => {
        const offlineApi = await import('../../../api/offline');
        const oldPath = '_flows/jack/test11/flow.yaml';
        const newPath = '_flows/jack/test11_new/flow.yaml';
        const calls: string[] = [];
        vi.mocked(offlineApi.moveOfflineFlow).mockImplementation(async () => {
            calls.push('move');
            return undefined as never;
        });
        const flushPendingDraftIfDirty = vi.fn(async () => {
            calls.push('flush');
            return true;
        });
        const onFlowPathRenamed = vi.fn();
        const { result, params } = renderTreeMutations({
            activeFlowPath: oldPath,
            draftSession: makeSession(oldPath),
            flushPendingDraftIfDirty,
            onFlowPathRenamed,
        });

        writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath));
        expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();

        act(() => {
            result.current.openRenameFlowDialogFromContext({
                id: 'flow-test11',
                name: 'test11',
                path: oldPath,
                kind: 'FLOW',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            });
            result.current.setRenameFlowName('test11_new');
        });
        await act(async () => {
            await result.current.handleRenameFlow();
        });

        expect(calls).toEqual(['flush', 'move']);
        expect(params.setActiveFlowPath).toHaveBeenCalledWith(newPath);
        expect(params.openFlowDocument).toHaveBeenCalledWith(newPath, {
            preferRecoverySnapshot: false,
            force: true,
            canLeaveDirty: true,
        });
        expect(params.openFlowDocument).not.toHaveBeenCalledWith(oldPath, expect.anything());
        expect(onFlowPathRenamed).toHaveBeenCalledWith(oldPath, newPath);
        expect(readRecoverySnapshot(1, oldPath)).toBeNull();
    });

    it('migrates the recovery snapshot when renaming a flow that is not open', async () => {
        const offlineApi = await import('../../../api/offline');
        const oldPath = '_flows/jack/other/flow.yaml';
        const newPath = '_flows/jack/other_renamed/flow.yaml';
        vi.mocked(offlineApi.moveOfflineFlow).mockResolvedValue(undefined as never);
        const { result, params } = renderTreeMutations({
            activeFlowPath: '_flows/jack/test/flow.yaml',
            draftSession: makeSession('_flows/jack/test/flow.yaml'),
        });

        writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath));

        act(() => {
            result.current.openRenameFlowDialogFromContext({
                id: 'flow-other',
                name: 'other',
                path: oldPath,
                kind: 'FLOW',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            });
            result.current.setRenameFlowName('other_renamed');
        });
        await act(async () => {
            await result.current.handleRenameFlow();
        });

        expect(offlineApi.moveOfflineFlow).toHaveBeenCalledWith(1, oldPath, newPath);
        expect(readRecoverySnapshot(1, oldPath)).toBeNull();
        expect(readRecoverySnapshot(1, newPath)).not.toBeNull();
        expect(params.openFlowDocument).not.toHaveBeenCalled();
        removeRecoverySnapshot(1, newPath);
    });

    it('renames a folder containing the active Flow and reopens the moved Flow', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.moveOfflineFolder).mockResolvedValue(undefined as never);
        const { result, params } = renderTreeMutations({
            activeFlowPath: '_flows/jack/test/flow.yaml',
            draftSession: makeSession('_flows/jack/test/flow.yaml'),
        });

        act(() => {
            result.current.openRenameFolderDialogFromContext({
                id: 'folder-jack',
                name: 'jack',
                path: '_flows/jack',
                kind: 'DIRECTORY',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            });
            result.current.setRenameFolderName('jack_renamed');
        });
        await act(async () => {
            await result.current.handleRenameFolder();
        });

        expect(offlineApi.moveOfflineFolder).toHaveBeenCalledWith(1, '_flows/jack', '_flows/jack_renamed');
        expect(params.leaveCurrentFlow).toHaveBeenCalledWith(params.draftSession);
        expect(params.setDraftSession).toHaveBeenCalledWith(null);
        expect(params.setActiveFlowPath).toHaveBeenCalledWith('_flows/jack_renamed/test/flow.yaml');
        expect(params.openFlowDocument).toHaveBeenCalledWith('_flows/jack_renamed/test/flow.yaml');
    });

    it('moves a flow via drag and migrates the active draft', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.moveOfflineFlow).mockResolvedValue(undefined as never);
        const { result, params } = renderTreeMutations({
            activeFlowPath: '_flows/jack/test11/flow.yaml',
            draftSession: makeSession('_flows/jack/test11/flow.yaml'),
            resolveTreeNode: () => ({
                id: 'flow-test11',
                name: 'test11',
                path: '_flows/jack/test11/flow.yaml',
                kind: 'FLOW',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            }),
        });

        await act(async () => {
            await result.current.handleMoveNode('jack/test11', 'archive/test11');
        });

        expect(offlineApi.moveOfflineFlow).toHaveBeenCalledWith(
            1, '_flows/jack/test11/flow.yaml', '_flows/archive/test11/flow.yaml');
        expect(params.leaveCurrentFlow).toHaveBeenCalledWith(params.draftSession);
        expect(params.setActiveFlowPath).toHaveBeenCalledWith('_flows/archive/test11/flow.yaml');
        expect(params.openFlowDocument).toHaveBeenCalledWith('_flows/archive/test11/flow.yaml');
        expect(params.refreshRepoTree).toHaveBeenCalled();
    });

    it('moves a folder via drag and reopens the flow under it', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.moveOfflineFolder).mockResolvedValue(undefined as never);
        const { result, params } = renderTreeMutations({
            resolveTreeNode: () => ({
                id: 'folder-jack',
                name: 'jack',
                path: '_flows/jack',
                kind: 'DIRECTORY',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            }),
        });

        await act(async () => {
            await result.current.handleMoveNode('jack/', 'archive/jack/');
        });

        expect(offlineApi.moveOfflineFolder).toHaveBeenCalledWith(1, '_flows/jack', '_flows/archive/jack');
        expect(params.setActiveFlowPath).toHaveBeenCalledWith('_flows/archive/jack/test/flow.yaml');
        expect(params.openFlowDocument).toHaveBeenCalledWith('_flows/archive/jack/test/flow.yaml');
    });

    it('refreshes the tree to roll back when a drag move fails', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.moveOfflineFlow).mockRejectedValue(new Error('目标位置已存在同名任务'));
        const { result, params } = renderTreeMutations({
            resolveTreeNode: () => ({
                id: 'flow-test',
                name: 'test',
                path: '_flows/jack/test/flow.yaml',
                kind: 'FLOW',
                children: [],
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
            }),
        });

        await act(async () => {
            await result.current.handleMoveNode('jack/test', 'archive/test');
        });

        expect(params.setActiveFlowPath).not.toHaveBeenCalled();
        expect(params.showFeedback).toHaveBeenCalledWith(expect.objectContaining({ tone: 'error' }));
        expect(params.refreshRepoTree).toHaveBeenCalled();
    });

    it.each(['group', 'flow'])('does not replace the editor after switching %s during a move', async (scope) => {
        const offlineApi = await import('../../../api/offline');
        let finishMove!: () => void;
        vi.mocked(offlineApi.moveOfflineFlow).mockImplementation(() => new Promise((resolve) => {
            finishMove = () => resolve(undefined as never);
        }));
        const { result, params, rerender } = renderTreeMutations({
            resolveTreeNode: () => ({
                id: 'test', name: 'test', path: '_flows/jack/test/flow.yaml', kind: 'FLOW',
                children: [], scheduleState: 'NONE', schedulePeriod: null, dependencyCount: 0,
            }),
        });
        let move!: Promise<void>;
        act(() => { move = result.current.handleMoveNode('jack/test', 'archive/test'); });
        if (scope === 'group') params.groupId = 2;
        params.activeFlowPath = '_flows/other/flow.yaml';
        params.draftSession = makeSession(params.activeFlowPath);
        rerender();
        await act(async () => { finishMove(); await move; });

        expect(params.setDraftSession).not.toHaveBeenCalled();
        expect(params.setActiveFlowPath).not.toHaveBeenCalled();
        expect(params.openFlowDocument).not.toHaveBeenCalled();
        if (scope === 'group') expect(params.showFeedback).not.toHaveBeenCalled();
    });

    it('dismisses the context menu with Escape', () => {
        const { result } = renderTreeMutations();
        act(() => result.current.setContextMenuOpen(true));
        act(() => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' })));
        expect(result.current.contextMenuOpen).toBe(false);
    });
});

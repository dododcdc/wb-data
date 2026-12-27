import { act, renderHook } from '@testing-library/react';
import { AxiosError } from 'axios';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import * as offlineApi from '../../../api/offline';
import { setSelectedOfflineBranch, clearSelectedOfflineBranch } from '../../../utils/offlineBranchStore';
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
import type { OfflineFlowDocument, OfflineRepoTreeNode } from '../../../api/offline';

function makeDeferred<T>() {
    const ctor = Promise as unknown as {
        withResolvers<U>(): { promise: Promise<U>; resolve: (value: U) => void; reject: (reason?: unknown) => void };
    };
    return ctor.withResolvers<T>();
}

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
        const oldPath = '_flows/jack/test11/flow.yaml';
        const newPath = '_flows/jack/test11_new/flow.yaml';
        vi.mocked(offlineApi.moveOfflineFlow).mockResolvedValue(undefined as never);
        const setActiveFlowPath = vi.fn();
        let liveSession: FlowDraftSession | null = makeSession(oldPath);
        let liveActive: string | null = oldPath;
        const openFlowDocument = vi.fn(async (p: string) => {
            liveSession = makeSession(p);
            liveActive = p;
            setActiveFlowPath(p);
            return true;
        });
        const { result } = renderTreeMutations({
            activeFlowPath: oldPath,
            draftSession: liveSession,
            setActiveFlowPath,
            openFlowDocument,
            getDraftRenameSnapshot: () => ({
                session: liveSession,
                activeFlowPath: liveActive,
                isSaving: false,
                hasSaveConflict: false,
                hasIncompleteTransferDraft: false,
                hasPendingDraftChanges: false,
                nodeEditorOpen: false,
                inFlightSavePromise: null,
                savingCount: 0,
            }),
        });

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

        expect(offlineApi.moveOfflineFlow).toHaveBeenCalledWith(1, oldPath, newPath);
        expect(liveActive).toBe(newPath);
        expect(liveSession?.path).toBe(newPath);
        expect(setActiveFlowPath).toHaveBeenCalledWith(newPath);
        expect(openFlowDocument).toHaveBeenCalledWith(newPath, expect.objectContaining({
            preferRecoverySnapshot: false,
            force: true,
            skipLeaveCurrent: true,
        }));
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

    it('writes local workingDraft snapshot before move and reopens without flushing old path', async () => {
        const offlineApi = await import('../../../api/offline');
        const oldPath = '_flows/jack/test11/flow.yaml';
        const newPath = '_flows/jack/test11_new/flow.yaml';
        const calls: string[] = [];
        let snapshotExistedInsideMoveMock = false;
        vi.mocked(offlineApi.moveOfflineFlow).mockImplementation(async () => {
            calls.push('move');
            snapshotExistedInsideMoveMock = readRecoverySnapshot(1, oldPath) !== null;
            return undefined as never;
        });
        const flushPendingDraftIfDirty = vi.fn(async () => {
            calls.push('flush');
            return true;
        });
        const onFlowPathRenamed = vi.fn();
        const setActiveFlowPath = vi.fn();
        let liveSession: FlowDraftSession | null = makeSession(oldPath);
        let liveActive: string | null = oldPath;
        const openFlowDocument = vi.fn(async (p: string) => {
            calls.push('open');
            liveSession = makeSession(p);
            liveActive = p;
            setActiveFlowPath(p);
            return true;
        });
        const { result } = renderTreeMutations({
            activeFlowPath: oldPath,
            draftSession: liveSession,
            flushPendingDraftIfDirty,
            onFlowPathRenamed,
            setActiveFlowPath,
            openFlowDocument,
            getDraftRenameSnapshot: () => ({
                session: liveSession,
                activeFlowPath: liveActive,
                isSaving: false,
                hasSaveConflict: false,
                hasIncompleteTransferDraft: false,
                hasPendingDraftChanges: false,
                nodeEditorOpen: false,
                inFlightSavePromise: null,
                savingCount: 0,
            }),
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

        expect(flushPendingDraftIfDirty).not.toHaveBeenCalled();
        expect(snapshotExistedInsideMoveMock).toBe(true);
        expect(calls).toEqual(['move', 'open']);
        expect(liveSession?.path).toBe(newPath);
        expect(liveActive).toBe(newPath);
        expect(openFlowDocument).toHaveBeenCalledWith(newPath, expect.objectContaining({
            preferRecoverySnapshot: false,
            force: true,
            skipLeaveCurrent: true,
        }));
        expect(openFlowDocument).not.toHaveBeenCalledWith(oldPath, expect.anything());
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
        expect(readRecoverySnapshot(1, newPath)?.document.flowId).toBe('other_renamed');
        expect(readRecoverySnapshot(1, newPath)?.document.path).toBe(newPath);
        expect(params.openFlowDocument).not.toHaveBeenCalled();
        expect(params.setActiveFlowPath).not.toHaveBeenCalled();
        expect(params.setDraftSession).not.toHaveBeenCalled();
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

    describe('rename/create 审查返工 P0/P1 与跨包命名契约', () => {
        const CONSECUTIVE_DOTS_MSG = '任务名称不能包含连续的点（..）';
        const SAVE_CONFLICT_BLOCK_MSG = '当前任务存在未处理的保存冲突，请先处理后再重命名';
        const NODE_EDITOR_OPEN_MSG = '请先关闭正在编辑的节点窗口后再重命名';
        const reopenFailMsg = (name: string) => `任务已重命名为 ${name}，但画布重新打开失败，请点击左侧新任务重试打开`;

        function openRename(
            result: { current: { openRenameFlowDialogFromContext: (node: OfflineRepoTreeNode) => void; setRenameFlowName: (name: string) => void } },
            path: string,
            newName: string,
        ) {
            act(() => {
                result.current.openRenameFlowDialogFromContext({
                    id: `flow-${path}`,
                    name: path.split('/').slice(-2)[0] ?? path,
                    path,
                    kind: 'FLOW',
                    children: [],
                    scheduleState: 'NONE',
                    schedulePeriod: null,
                    dependencyCount: 0,
                });
                result.current.setRenameFlowName(newName);
            });
        }

        function makeSnap(session: FlowDraftSession | null, activeFlowPath: string | null, extra: Record<string, unknown> = {}) {
            return {
                session,
                activeFlowPath,
                isSaving: false,
                hasSaveConflict: false,
                hasIncompleteTransferDraft: false,
                hasPendingDraftChanges: false,
                nodeEditorOpen: false,
                inFlightSavePromise: null,
                savingCount: 0,
                ...extra,
            };
        }

        beforeEach(() => {
            localStorage.clear();
            clearSelectedOfflineBranch(1);
            vi.mocked(offlineApi.moveOfflineFlow).mockReset();
            vi.mocked(offlineApi.saveOfflineFlowDocument).mockReset();
            vi.mocked(offlineApi.moveOfflineFlow).mockResolvedValue(undefined as never);
        });

        it('同名重命名直接关闭弹窗无操作：0 flush、0 move、0 重开、恢复快照保留', async () => {
            const path = '_flows/jack/daily_stats/flow.yaml';
            writeRecoverySnapshot(1, path, makeRecoverySnapshot(path));
            const flushPendingDraftIfDirty = vi.fn().mockResolvedValue(true);
            const { result, params } = renderTreeMutations({
                activeFlowPath: path,
                draftSession: makeSession(path),
                flushPendingDraftIfDirty,
            });
            openRename(result, path, 'daily_stats');

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(result.current.renameFlowDialogOpen).toBe(false);
            expect(flushPendingDraftIfDirty).not.toHaveBeenCalled();
            expect(offlineApi.moveOfflineFlow).not.toHaveBeenCalled();
            expect(offlineApi.saveOfflineFlowDocument).not.toHaveBeenCalled();
            expect(params.openFlowDocument).not.toHaveBeenCalled();
            expect(readRecoverySnapshot(1, path)).not.toBeNull();
            removeRecoverySnapshot(1, path);
        });

        it.each([
            ['a..b', CONSECUTIVE_DOTS_MSG],
            [' abc ', FLOW_NAME_INVALID_MESSAGE],
            ['abc ', FLOW_NAME_INVALID_MESSAGE],
            ['   ', FLOW_NAME_INVALID_MESSAGE],
        ])('新建任务名称 %j 不 trim 内联报错且 0 创建请求', async (rawName, expectedMessage) => {
            const { result } = renderTreeMutations();
            act(() => {
                result.current.openRootNewFlowDialog();
                result.current.setNewFlowName(rawName);
            });
            await act(async () => {
                await result.current.handleCreateFlow();
            });

            expect(offlineApi.saveOfflineFlowDocument).not.toHaveBeenCalled();
            expect(result.current.newFlowDialogOpen).toBe(true);
            expect(result.current.newFlowName).toBe(rawName);
            expect(result.current.newFlowError).toBe(expectedMessage);
        });

        it.each([
            ['a..b', CONSECUTIVE_DOTS_MSG],
            [' abc ', FLOW_NAME_INVALID_MESSAGE],
            ['abc ', FLOW_NAME_INVALID_MESSAGE],
        ])('重命名名称 %j 不 trim 内联报错且 0 move 请求', async (rawName, expectedMessage) => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const { result } = renderTreeMutations({ draftSession: makeSession(oldPath) });
            openRename(result, oldPath, rawName);

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(offlineApi.moveOfflineFlow).not.toHaveBeenCalled();
            expect(result.current.renameFlowDialogOpen).toBe(true);
            expect(result.current.renameFlowName).toBe(rawName);
            expect(result.current.renameFlowError).toBe(expectedMessage);
        });

        it('合法单点 a.b 新建通过并发送原名请求', async () => {
            vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument('_flows/a.b/flow.yaml'));
            const { result } = renderTreeMutations();
            act(() => {
                result.current.openRootNewFlowDialog();
                result.current.setNewFlowName('a.b');
            });
            await act(async () => {
                await result.current.handleCreateFlow();
            });
            expect(result.current.newFlowError).toBe('');
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({ path: '_flows/a.b/flow.yaml' }));
        });

        it('未裁决服务端保存冲突（hasUnresolvedSaveConflict / hasSaveConflict）拦截改名且 0 move 0 flush', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const flushPendingDraftIfDirty = vi.fn().mockResolvedValue(true);
            const { result } = renderTreeMutations({
                draftSession: makeSession(oldPath),
                flushPendingDraftIfDirty,
                hasUnresolvedSaveConflict: true,
            });
            openRename(result, oldPath, 'valid_new_name');

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(flushPendingDraftIfDirty).not.toHaveBeenCalled();
            expect(offlineApi.moveOfflineFlow).not.toHaveBeenCalled();
            expect(result.current.renameFlowDialogOpen).toBe(true);
            expect(result.current.renameFlowError).toBe(SAVE_CONFLICT_BLOCK_MSG);
        });

        it('节点编辑器窗口正打开（nodeEditorOpen=true）时拦截改名并提示先关闭窗口', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const flushPendingDraftIfDirty = vi.fn().mockResolvedValue(true);
            const { result } = renderTreeMutations({
                draftSession: makeSession(oldPath),
                flushPendingDraftIfDirty,
                getDraftRenameSnapshot: () => makeSnap(makeSession(oldPath), oldPath, { nodeEditorOpen: true }),
            });
            openRename(result, oldPath, 'valid_new_name');

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(flushPendingDraftIfDirty).not.toHaveBeenCalled();
            expect(offlineApi.moveOfflineFlow).not.toHaveBeenCalled();
            expect(result.current.renameFlowDialogOpen).toBe(true);
            expect(result.current.renameFlowError).toBe(NODE_EDITOR_OPEN_MSG);
        });

        it('pendingDraft ref 有残留但节点窗口已关闭（nodeEditorOpen=false）时不误判为窗口打开', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const newPath = '_flows/jack/valid_new_name/flow.yaml';
            let liveSession: FlowDraftSession | null = makeSession(oldPath);
            const openFlowDocument = vi.fn(async (p: string) => {
                liveSession = makeSession(p);
                return true;
            });
            const flushPendingDraftIfDirty = vi.fn().mockResolvedValue(false);
            const { result } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: liveSession,
                flushPendingDraftIfDirty,
                openFlowDocument,
                getDraftRenameSnapshot: () => makeSnap(liveSession, oldPath, {
                    nodeEditorOpen: false,
                    hasPendingDraftChanges: true,
                    inFlightSavePromise: Promise.resolve(false),
                }),
            });
            openRename(result, oldPath, 'valid_new_name');
            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(flushPendingDraftIfDirty).not.toHaveBeenCalled();
            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(liveSession?.path).toBe(newPath);
        });

        it('普通脏草稿（hasFlowDraftChanges）不拦截改名、不往旧路径 flush 而直接 move', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const dirtySession = makeSession(oldPath);
            dirtySession.workingDraft = { ...dirtySession.workingDraft, layout: { n1: { x: 10, y: 20 } } };
            let liveSession: FlowDraftSession | null = dirtySession;
            const flushPendingDraftIfDirty = vi.fn().mockResolvedValue(false);
            const openFlowDocument = vi.fn(async (p: string) => {
                liveSession = makeSession(p);
                return true;
            });
            const { result } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: dirtySession,
                flushPendingDraftIfDirty,
                openFlowDocument,
                getDraftRenameSnapshot: () => makeSnap(liveSession, oldPath),
            });
            openRename(result, oldPath, 'valid_new_name');
            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(flushPendingDraftIfDirty).not.toHaveBeenCalled();
            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(liveSession?.path).toBe('_flows/jack/valid_new_name/flow.yaml');
        });

        it('stale-recovery 冲突与未完成传输草稿不阻塞改名而随本地快照带走', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const conflictSession = makeSession(oldPath);
            conflictSession.conflict = { kind: 'stale-recovery', snapshot: makeRecoverySnapshot(oldPath) };
            let liveSession: FlowDraftSession | null = conflictSession;
            const flushPendingDraftIfDirty = vi.fn().mockRejectedValue(new Error('旧中文名禁止保存'));
            const openFlowDocument = vi.fn(async (p: string) => {
                liveSession = makeSession(p);
                return true;
            });
            const { result } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: conflictSession,
                flushPendingDraftIfDirty,
                openFlowDocument,
                getDraftRenameSnapshot: () => makeSnap(liveSession, oldPath, { hasIncompleteTransferDraft: true }),
            });
            openRename(result, oldPath, 'valid_new_name');
            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(flushPendingDraftIfDirty).not.toHaveBeenCalled();
            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(liveSession?.path).toBe('_flows/jack/valid_new_name/flow.yaml');
        });

        it('重命名 pending 期间弹窗禁止关闭、重复调用提交也只发 1 次 move，完成后恢复可关闭', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const deferred = makeDeferred<undefined>();
            vi.mocked(offlineApi.moveOfflineFlow).mockImplementation(() => deferred.promise as Promise<never>);
            const { result } = renderTreeMutations({ draftSession: makeSession(oldPath) });
            openRename(result, oldPath, 'valid_new_name');

            let firstRun!: Promise<void>;
            act(() => {
                firstRun = result.current.handleRenameFlow();
            });
            expect(result.current.renameFlowLoading).toBe(true);

            act(() => {
                result.current.setRenameFlowDialogOpen(false);
            });
            expect(result.current.renameFlowDialogOpen).toBe(true);

            await act(async () => {
                await result.current.handleRenameFlow();
            });
            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);

            await act(async () => {
                deferred.resolve(undefined);
                await firstRun;
            });
            expect(result.current.renameFlowLoading).toBe(false);
            expect(result.current.renameFlowDialogOpen).toBe(false);
        });

        it('move 本身失败时走移动失败内联报错，不重开画布、不删快照、不跳后处理', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath));
            vi.mocked(offlineApi.moveOfflineFlow).mockRejectedValue(makeBackendError('移动任务失败：目标已存在'));
            const { result, params } = renderTreeMutations({ draftSession: makeSession(oldPath) });
            openRename(result, oldPath, 'valid_new_name');

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(result.current.renameFlowDialogOpen).toBe(true);
            expect(result.current.renameFlowError).toBe('移动任务失败：目标已存在');
            expect(params.openFlowDocument).not.toHaveBeenCalled();
            expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();
            expect(params.refreshRepoTree).not.toHaveBeenCalled();
            removeRecoverySnapshot(1, oldPath);
        });

        it('move 成功但 openFlowDocument 返回 false：保留旧恢复快照、刷新目录树、持久提示打开失败且不盖成功 toast、不重发 move', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const newPath = '_flows/jack/valid_new_name/flow.yaml';
            writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath));
            const refreshDirectories = vi.fn().mockResolvedValue(undefined);
            const onFlowPathRenamed = vi.fn();
            const { result, params } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: makeSession(oldPath),
                refreshDirectories,
                onFlowPathRenamed,
                openFlowDocument: vi.fn().mockResolvedValue(false),
                getDraftRenameSnapshot: () => makeSnap(makeSession(oldPath), oldPath),
            });
            openRename(result, oldPath, 'valid_new_name');

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(params.openFlowDocument).toHaveBeenCalledTimes(1);
            expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();
            expect(refreshDirectories).toHaveBeenCalled();
            expect(onFlowPathRenamed).toHaveBeenCalledWith(oldPath, newPath);
            const calls = vi.mocked(params.showFeedback).mock.calls;
            const last = calls[calls.length - 1]?.[0];
            expect(last?.tone).toBe('error');
            expect(`${last?.title ?? ''}${last?.detail ?? ''}`).toContain(reopenFailMsg('valid_new_name'));
            expect(calls.some(([p]) => p.title === '任务已重命名' && p.tone === 'success')).toBe(false);
            removeRecoverySnapshot(1, oldPath);
        });

        it('move 成功但 openFlowDocument reject：不重发 move、保留旧快照并给持久失败提示', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath));
            const { result, params } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: makeSession(oldPath),
                openFlowDocument: vi.fn().mockRejectedValue(new Error('加载超时')),
                getDraftRenameSnapshot: () => makeSnap(makeSession(oldPath), oldPath),
            });
            openRename(result, oldPath, 'valid_new_name');

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();
            const calls = vi.mocked(params.showFeedback).mock.calls;
            const last = calls[calls.length - 1]?.[0];
            expect(last?.tone).toBe('error');
            expect(`${last?.title ?? ''}${last?.detail ?? ''}`).toContain(reopenFailMsg('valid_new_name'));
            removeRecoverySnapshot(1, oldPath);
        });

        it('openFlowDocument 返回 true 但实时会话未对应 newPath 时也不删旧快照', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath));
            const { result } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: makeSession(oldPath),
                openFlowDocument: vi.fn().mockResolvedValue(true),
                getDraftRenameSnapshot: () => makeSnap(makeSession(oldPath), oldPath),
            });
            openRename(result, oldPath, 'valid_new_name');

            await act(async () => {
                await result.current.handleRenameFlow();
            });

            expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();
            removeRecoverySnapshot(1, oldPath);
        });

        it('move 异步期间用户已切到任务 C：move 成功后不强制切到 B，晚到结果不覆盖 C 会话', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            const pathC = '_flows/jack/task_c/flow.yaml';
            const deferred = makeDeferred<undefined>();
            vi.mocked(offlineApi.moveOfflineFlow).mockImplementation(() => deferred.promise as Promise<never>);
            let liveActive: string | null = oldPath;
            let liveSession: FlowDraftSession | null = makeSession(oldPath);
            const openFlowDocument = vi.fn().mockResolvedValue(true);
            const setActiveFlowPath = vi.fn();
            const setDraftSession = vi.fn();
            const makeProps = (activePath: string | null, session: FlowDraftSession | null) => ({
                groupId: 1,
                activeFlowPath: activePath,
                draftSession: session,
                refreshRepoTree: vi.fn().mockResolvedValue(undefined),
                openFlowDocument,
                leaveCurrentFlow: vi.fn(),
                setActiveFlowPath,
                setDraftSession,
                showFeedback: vi.fn(),
                resolveTreeNode: () => null,
                getDraftRenameSnapshot: () => makeSnap(liveSession, liveActive),
            });
            const { result, rerender } = renderHook(
                (props) => useOfflineTreeMutations(props),
                { initialProps: makeProps(oldPath, makeSession(oldPath)) },
            );
            openRename(result, oldPath, 'valid_new_name');

            let run!: Promise<void>;
            act(() => { run = result.current.handleRenameFlow(); });
            await act(async () => {
                await Promise.resolve();
            });
            liveActive = pathC;
            liveSession = makeSession(pathC);
            rerender(makeProps(pathC, liveSession));

            await act(async () => {
                deferred.resolve(undefined);
                await run;
            });

            expect(openFlowDocument).not.toHaveBeenCalled();
            expect(setActiveFlowPath).not.toHaveBeenCalled();
            expect(setDraftSession).not.toHaveBeenCalled();
            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
        });

        it('分支在 move 进行中切换：旧序号操作失效，不 setActiveFlowPath / 不 openFlowDocument / 不删旧快照', async () => {
            setSelectedOfflineBranch(1, 'branch-a');
            const oldPath = '_flows/jack/test11/flow.yaml';
            writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath), 'branch-a');
            const deferred = makeDeferred<undefined>();
            vi.mocked(offlineApi.moveOfflineFlow).mockImplementation(() => deferred.promise as Promise<never>);
            const { result, params } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: makeSession(oldPath),
            });
            openRename(result, oldPath, 'valid_new_name');

            let run!: Promise<void>;
            act(() => { run = result.current.handleRenameFlow(); });
            act(() => { setSelectedOfflineBranch(1, 'branch-b'); });
            await act(async () => {
                deferred.resolve(undefined);
                await run;
            });

            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(params.openFlowDocument).not.toHaveBeenCalled();
            expect(params.setActiveFlowPath).not.toHaveBeenCalled();
            expect(params.setDraftSession).not.toHaveBeenCalled();
            expect(readRecoverySnapshot(1, oldPath, 'branch-a')).not.toBeNull();
            expect(readRecoverySnapshot(1, oldPath, 'branch-b')).toBeNull();
            clearSelectedOfflineBranch(1);
            removeRecoverySnapshot(1, oldPath, 'branch-a');
        });

        it('组件卸载后延迟返回的 move 不再触发画布切换或快照清理', async () => {
            const oldPath = '_flows/jack/test11/flow.yaml';
            writeRecoverySnapshot(1, oldPath, makeRecoverySnapshot(oldPath));
            const deferred = makeDeferred<undefined>();
            vi.mocked(offlineApi.moveOfflineFlow).mockImplementation(() => deferred.promise as Promise<never>);
            const { result, params, unmount } = renderTreeMutations({
                activeFlowPath: oldPath,
                draftSession: makeSession(oldPath),
            });
            openRename(result, oldPath, 'valid_new_name');

            let run!: Promise<void>;
            act(() => { run = result.current.handleRenameFlow(); });
            unmount();
            await act(async () => {
                deferred.resolve(undefined);
                await run;
            });

            expect(params.openFlowDocument).not.toHaveBeenCalled();
            expect(params.setActiveFlowPath).not.toHaveBeenCalled();
            expect(params.setDraftSession).not.toHaveBeenCalled();
            expect(readRecoverySnapshot(1, oldPath)).not.toBeNull();
            removeRecoverySnapshot(1, oldPath);
        });

        it('_flows_backup/T 目录新建任务时上下文父目录与提交路径均不被截断', async () => {
            vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument());
            const { result } = renderTreeMutations();

            act(() => {
                result.current.openNewFlowDialogFromContext({
                    id: 'dir-backup',
                    name: 'T',
                    path: '_flows/_flows_backup/T',
                    kind: 'DIRECTORY',
                    children: [],
                    scheduleState: 'NONE',
                    schedulePeriod: null,
                    dependencyCount: 0,
                });
            });
            expect(result.current.newFlowParentPath).toBe('_flows_backup/T');

            act(() => { result.current.setNewFlowName('daily_stats'); });
            await act(async () => {
                await result.current.handleCreateFlow();
            });
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenCalledWith(expect.objectContaining({
                path: '_flows/_flows_backup/T/daily_stats/flow.yaml',
            }));
        });

        it('手动输入父目录 _flows_backup/T 提交路径正确，中文目录 _flows/模拟验收 也正常', async () => {
            vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument());
            const { result } = renderTreeMutations();

            act(() => {
                result.current.openRootNewFlowDialog();
                result.current.setNewFlowParentPath('_flows_backup/T');
                result.current.setNewFlowName('daily_stats');
            });
            await act(async () => {
                await result.current.handleCreateFlow();
            });
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenLastCalledWith(expect.objectContaining({
                path: '_flows/_flows_backup/T/daily_stats/flow.yaml',
            }));

            act(() => {
                result.current.openNewFlowDialogFromContext({
                    id: 'dir-cn',
                    name: '模拟验收',
                    path: '_flows/模拟验收',
                    kind: 'DIRECTORY',
                    children: [],
                    scheduleState: 'NONE',
                    schedulePeriod: null,
                    dependencyCount: 0,
                });
                result.current.setNewFlowName('daily_stats_cn');
            });
            await act(async () => {
                await result.current.handleCreateFlow();
            });
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenLastCalledWith(expect.objectContaining({
                path: '_flows/模拟验收/daily_stats_cn/flow.yaml',
            }));
        });

        it('真实子文件夹路径 _flows/_flows/T 入站剥一次后状态存相对 _flows/T，提交拼成 _flows/_flows/T（不二次剥根）', async () => {
            vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument());
            const { result } = renderTreeMutations();

            act(() => {
                result.current.openNewFlowDialogFromContext({
                    id: 'dir-underscore-flows',
                    name: 'T',
                    path: '_flows/_flows/T',
                    kind: 'DIRECTORY',
                    children: [],
                    scheduleState: 'NONE',
                    schedulePeriod: null,
                    dependencyCount: 0,
                });
            });
            expect(result.current.newFlowParentPath).toBe('_flows/T');

            act(() => { result.current.setNewFlowName('job1'); });
            await act(async () => { await result.current.handleCreateFlow(); });
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenLastCalledWith(expect.objectContaining({
                path: '_flows/_flows/T/job1/flow.yaml',
            }));
        });

        it('内部相对父目录已是 _flows/T 时手动 setNewFlowParentPath 后提交也绝不二次剥根', async () => {
            vi.mocked(offlineApi.saveOfflineFlowDocument).mockResolvedValue(makeDocument());
            const { result } = renderTreeMutations();

            act(() => {
                result.current.openRootNewFlowDialog();
                result.current.setNewFlowParentPath('_flows/T');
                result.current.setNewFlowName('job2');
            });
            await act(async () => { await result.current.handleCreateFlow(); });
            expect(offlineApi.saveOfflineFlowDocument).toHaveBeenLastCalledWith(expect.objectContaining({
                path: '_flows/_flows/T/job2/flow.yaml',
            }));
        });

        it('切组（groupId 1→2）在途 openFlowDocument 挂起时立即释放暂停并作废旧序号，迟到 resolve 不清组 2 会话、不改 URL', async () => {
            const oldPath = '_flows/shared/flow.yaml';
            const openDocDeferred = makeDeferred<boolean>();
            const openFlowDocument = vi.fn(() => openDocDeferred.promise);
            const setActiveFlowPath = vi.fn();
            const setDraftSession = vi.fn();
            const onFlowPathRenamed = vi.fn();
            const setDraftPersistencePaused = vi.fn();
            const docG1 = { ...makeDocument(oldPath), groupId: 1 };
            const docG2 = { ...makeDocument(oldPath), groupId: 2 };
            const sessionG1: FlowDraftSession = { ...makeSession(oldPath), baseDocument: docG1, workingDraft: docG1 };
            const sessionG2: FlowDraftSession = { ...makeSession(oldPath), baseDocument: docG2, workingDraft: docG2 };
            let liveSession: FlowDraftSession = sessionG1;

            const { result, rerender } = renderHook(
                (props: { gid: number; activePath: string; session: FlowDraftSession }) => useOfflineTreeMutations({
                    groupId: props.gid,
                    activeFlowPath: props.activePath,
                    draftSession: props.session,
                    refreshRepoTree: vi.fn().mockResolvedValue(undefined),
                    openFlowDocument,
                    leaveCurrentFlow: vi.fn(),
                    setActiveFlowPath,
                    setDraftSession,
                    showFeedback: vi.fn(),
                    resolveTreeNode: () => null,
                    getDraftRenameSnapshot: () => makeSnap(liveSession, props.activePath, {
                        activeFlowPath: liveSession.path,
                    }),
                    setDraftPersistencePaused,
                    onFlowPathRenamed,
                }),
                { initialProps: { gid: 1, activePath: oldPath, session: sessionG1 } },
            );

            openRename(result, oldPath, 'shared_renamed');
            let runPromise!: Promise<void>;
            act(() => {
                runPromise = result.current.handleRenameFlow();
            });
            await act(async () => {
                for (let i = 0; i < 10; i++) await Promise.resolve();
            });
            expect(offlineApi.moveOfflineFlow).toHaveBeenCalledTimes(1);
            expect(openFlowDocument).toHaveBeenCalledTimes(1);
            expect(setDraftPersistencePaused).toHaveBeenLastCalledWith(true);

            // 切到组 2，并在组 2 打开同路径会话
            liveSession = sessionG2;
            act(() => {
                rerender({ gid: 2, activePath: oldPath, session: sessionG2 });
            });

            // 关键：切组后必须立刻释放暂停锁，不能等旧 openFlowDocument 返回
            expect(setDraftPersistencePaused).toHaveBeenLastCalledWith(false);

            setActiveFlowPath.mockClear();
            setDraftSession.mockClear();
            onFlowPathRenamed.mockClear();

            await act(async () => {
                openDocDeferred.resolve(true);
                await runPromise;
            });

            expect(setDraftSession).not.toHaveBeenCalled();
            expect(setActiveFlowPath).not.toHaveBeenCalled();
            expect(onFlowPathRenamed).not.toHaveBeenCalled();
            expect(result.current.renameFlowInProgress).toBe(false);
        });
    });

    it('dismisses the context menu with Escape', () => {
        const { result } = renderTreeMutations();
        act(() => result.current.setContextMenuOpen(true));
        act(() => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' })));
        expect(result.current.contextMenuOpen).toBe(false);
    });
});

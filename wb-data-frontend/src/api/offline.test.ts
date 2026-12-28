import { beforeEach, describe, expect, it, vi } from 'vitest';

const requestMock = vi.hoisted(() => ({
    delete: vi.fn(),
    get: vi.fn(),
    patch: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
}));

vi.mock('../utils/request', () => ({
    default: requestMock,
}));

import {
    buildExecutionListSearchParams,
    commitOfflineCurrentFlow,
    commitOfflineRepo,
    getOfflineFlowDocument,
    createBranch,
    createOfflineDocumentDebugExecution,
    getOfflineExecutionLogs,
    getOfflineRepoStatus,
    listBranches,
    listOfflineExecutions,
    mergeBranch,
    pushOfflineCurrentFlow,
    pushOfflineRepo,
    rebuildOfflineRepo,
    saveOfflineFlowDocument,
    switchBranch,
    syncBranchFromMain,
    testGitHubConnection,
    updateOfflineScheduleStatus,
} from './offline';

describe('offline API group-scoped routes', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('keeps original document GET and repository commit configs without branch options', async () => {
        await getOfflineFlowDocument(1, 'a/b');
        await commitOfflineRepo(1, '保存');
        expect(requestMock.get).toHaveBeenCalledWith('/api/v1/groups/1/offline/flows/document?path=a%2Fb');
        expect(requestMock.post).toHaveBeenCalledWith('/api/v1/groups/1/offline/repo/commit', { message: '保存' }, {
            headers: { 'Content-Type': 'application/json' },
        });
    });

    it('uses the group-scoped route for repo status', async () => {
        await getOfflineRepoStatus(4);

        expect(requestMock.get).toHaveBeenCalledWith('/api/v1/groups/4/offline/repo/status');
    });

    it('sends includePendingDeletions only when specified for current task commit', async () => {
        await commitOfflineCurrentFlow(4, '_flows/demo/flow.yaml', '提交任务');
        await commitOfflineCurrentFlow(4, '_flows/demo/flow.yaml', '含删除提交', { includePendingDeletions: true });
        await commitOfflineCurrentFlow(4, '_flows/demo/flow.yaml', '不含删除提交', { includePendingDeletions: false });

        expect(requestMock.post).toHaveBeenNthCalledWith(
            1,
            '/api/v1/groups/4/offline/repo/commit/flow',
            { flowPath: '_flows/demo/flow.yaml', message: '提交任务' },
            { headers: { 'Content-Type': 'application/json' } },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            2,
            '/api/v1/groups/4/offline/repo/commit/flow',
            { flowPath: '_flows/demo/flow.yaml', message: '含删除提交', includePendingDeletions: true },
            { headers: { 'Content-Type': 'application/json' } },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            3,
            '/api/v1/groups/4/offline/repo/commit/flow',
            { flowPath: '_flows/demo/flow.yaml', message: '不含删除提交', includePendingDeletions: false },
            { headers: { 'Content-Type': 'application/json' } },
        );
    });

    it('uses the group-scoped route and omits groupId from document save body', async () => {
        await saveOfflineFlowDocument({
            groupId: 4,
            path: '_flows/jack/test/flow.yaml',
            documentHash: 'hash',
            documentUpdatedAt: 100,
            stages: [],
            edges: [],
            layout: {},
            runtimeTimezone: 'Asia/Shanghai',
        });

        expect(requestMock.put).toHaveBeenCalledWith(
            '/api/v1/groups/4/offline/flows/document',
            {
                path: '_flows/jack/test/flow.yaml',
                documentHash: 'hash',
                documentUpdatedAt: 100,
                stages: [],
                edges: [],
                layout: {},
                runtimeTimezone: 'Asia/Shanghai',
            },
            { headers: { 'Content-Type': 'application/json' } },
        );
    });

    it('sends an explicit parameter binding change', async () => {
        await saveOfflineFlowDocument({
            groupId: 4,
            path: '_flows/jack/test/flow.yaml',
            documentHash: 'hash',
            documentUpdatedAt: 100,
            stages: [],
            runtimeTimezone: 'Asia/Shanghai',
            parameterBinding: {
                parameterGroupId: 12,
                expectedVersion: 3,
            },
        });

        expect(requestMock.put).toHaveBeenCalledWith(
            '/api/v1/groups/4/offline/flows/document',
            expect.objectContaining({
                parameterBinding: {
                    parameterGroupId: 12,
                    expectedVersion: 3,
                },
            }),
            { headers: { 'Content-Type': 'application/json' } },
        );
    });

    it('sends execution parameter overrides without groupId in the request body', async () => {
        await createOfflineDocumentDebugExecution({
            groupId: 4,
            flowPath: '_flows/jack/test/flow.yaml',
            documentHash: 'hash',
            documentUpdatedAt: 100,
            stages: [],
            edges: [],
            layout: {},
            selectedTaskIds: ['query'],
            mode: 'SELECTED',
            parameterOverrides: {
                name: '李雷',
                v_day: '20260815',
            },
        });

        expect(requestMock.post).toHaveBeenCalledWith(
            '/api/v1/groups/4/offline/executions/debug/document',
            expect.objectContaining({
                parameterOverrides: {
                    name: '李雷',
                    v_day: '20260815',
                },
            }),
            { headers: { 'Content-Type': 'application/json' } },
        );
        expect(requestMock.post.mock.calls[0][1]).not.toHaveProperty('groupId');
    });

    it('uses the group-scoped route and omits groupId from schedule status body', async () => {
        await updateOfflineScheduleStatus({
            groupId: 4,
            path: '_flows/jack/test/flow.yaml',
            enabled: true,
            contentHash: 'hash',
            fileUpdatedAt: 100,
        });

        expect(requestMock.patch).toHaveBeenCalledWith(
            '/api/v1/groups/4/offline/schedules/status',
            {
                path: '_flows/jack/test/flow.yaml',
                enabled: true,
                contentHash: 'hash',
                fileUpdatedAt: 100,
            },
            { headers: { 'Content-Type': 'application/json' } },
        );
    });

    it('configures extended timeouts for remote Git operations', async () => {
        await pushOfflineRepo(4);
        await pushOfflineCurrentFlow(4, '_flows/demo/flow.yaml');
        await rebuildOfflineRepo(4);
        await testGitHubConnection(4, 'github', 'user', 'tok', 'https://github.com', 'owner');
        await listBranches(4);
        await createBranch(4, 'feature/test', 'main');
        await switchBranch(4, 'feature/test');
        await mergeBranch(4, 'feature/test', 'main');
        await syncBranchFromMain(4, 'feature/test');

        expect(requestMock.post).toHaveBeenNthCalledWith(
            1,
            '/api/v1/groups/4/offline/repo/push',
            {},
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            2,
            '/api/v1/groups/4/offline/repo/push/flow',
            { flowPath: '_flows/demo/flow.yaml' },
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            3,
            '/api/v1/groups/4/offline/repo/push/rebuild',
            {},
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            4,
            '/api/v1/groups/4/git/config/test',
            {
                provider: 'github',
                username: 'user',
                token: 'tok',
                baseUrl: 'https://github.com',
                owner: 'owner',
            },
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
        expect(requestMock.get).toHaveBeenCalledWith(
            '/api/v1/groups/4/offline/repo/branches',
            { timeout: 90_000 },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            5,
            '/api/v1/groups/4/offline/repo/branch',
            { name: 'feature/test', baseBranch: 'main' },
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
        expect(requestMock.put).toHaveBeenCalledWith(
            '/api/v1/groups/4/offline/repo/branch/switch',
            { branch: 'feature/test' },
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            6,
            '/api/v1/groups/4/offline/repo/branch/merge',
            { source: 'feature/test', target: 'main' },
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
        expect(requestMock.post).toHaveBeenNthCalledWith(
            7,
            '/api/v1/groups/4/offline/repo/branch/sync-main',
            { targetBranch: 'feature/test' },
            {
                timeout: 90_000,
                headers: { 'Content-Type': 'application/json' },
            },
        );
    });

    it('builds execution search params and list URL with optional requestedBy filter', async () => {
        expect(buildExecutionListSearchParams('_flows/demo/flow.yaml').toString()).toBe(
            'flowPath=_flows%2Fdemo%2Fflow.yaml',
        );
        expect(buildExecutionListSearchParams('_flows/demo/flow.yaml', 42).toString()).toBe(
            'flowPath=_flows%2Fdemo%2Fflow.yaml&requestedBy=42',
        );

        await listOfflineExecutions(4, '_flows/demo/flow.yaml');
        await listOfflineExecutions(4, '_flows/demo/flow.yaml', 42);

        expect(requestMock.get).toHaveBeenNthCalledWith(
            1,
            '/api/v1/groups/4/offline/executions?flowPath=_flows%2Fdemo%2Fflow.yaml',
        );
        expect(requestMock.get).toHaveBeenNthCalledWith(
            2,
            '/api/v1/groups/4/offline/executions?flowPath=_flows%2Fdemo%2Fflow.yaml&requestedBy=42',
        );
    });

    it('omits taskId query param when loading all execution logs', async () => {
        await getOfflineExecutionLogs(4, 'exec/1');
        await getOfflineExecutionLogs(4, 'exec/1', undefined);
        await getOfflineExecutionLogs(4, 'exec/1', null);
        await getOfflineExecutionLogs(4, 'exec/1', '');
        await getOfflineExecutionLogs(4, 'exec/1', '   ');
        await getOfflineExecutionLogs(4, 'exec/1', 'sql_node_1');

        expect(requestMock.get).toHaveBeenNthCalledWith(1, '/api/v1/groups/4/offline/executions/exec%2F1/logs');
        expect(requestMock.get).toHaveBeenNthCalledWith(2, '/api/v1/groups/4/offline/executions/exec%2F1/logs');
        expect(requestMock.get).toHaveBeenNthCalledWith(3, '/api/v1/groups/4/offline/executions/exec%2F1/logs');
        expect(requestMock.get).toHaveBeenNthCalledWith(4, '/api/v1/groups/4/offline/executions/exec%2F1/logs');
        expect(requestMock.get).toHaveBeenNthCalledWith(5, '/api/v1/groups/4/offline/executions/exec%2F1/logs');
        expect(requestMock.get).toHaveBeenNthCalledWith(
            6,
            '/api/v1/groups/4/offline/executions/exec%2F1/logs?taskId=sql_node_1',
        );
    });
});

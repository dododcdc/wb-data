import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { getOfflineRepoTreeChildren } from '../../../api/offline';
import type { OfflineRepoTreeChildrenResponse, OfflineRepoTreeNode } from '../../../api/offline';
import { useAuthStore } from '../../../utils/auth';
import { buildRepoTreeEntries } from './repoTreePaths';
import { useOfflineRepoTree } from './useOfflineRepoTree';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineRepoTreeChildren: vi.fn(),
    };
});

function flowNode(path: string, name: string): OfflineRepoTreeNode {
    return {
        id: path,
        kind: 'FLOW',
        name,
        path,
        children: [],
        scheduleState: 'NONE',
        schedulePeriod: null,
        dependencyCount: 0,
    };
}

function dirNode(path: string, name: string): OfflineRepoTreeNode {
    return {
        id: path,
        kind: 'DIRECTORY',
        name,
        path,
        children: [],
        scheduleState: 'NONE',
        schedulePeriod: null,
        dependencyCount: 0,
        hasChildren: true,
    };
}

describe('useOfflineRepoTree recentFlowNodes', () => {
    beforeEach(() => {
        vi.mocked(getOfflineRepoTreeChildren).mockReset();
        useAuthStore.setState({
            token: 'token',
            currentGroup: { id: 4, name: 'policy', description: '', role: 'DEVELOPER' },
            contextLoaded: true,
        });
    });

    afterEach(() => {
        vi.restoreAllMocks();
    });

    it('keeps recent entries stable before and after expanding their business directory', async () => {
        const recentFlow = flowNode('_flows/xiong_dev/xxxx/flow.yaml', 'xxxx');
        vi.mocked(getOfflineRepoTreeChildren).mockImplementation(async (_groupId, params): Promise<OfflineRepoTreeChildrenResponse> => {
            if (params?.includeRecent) {
                return {
                    groupId: 4,
                    rootName: 'policy',
                    parentPath: '_flows',
                    children: [dirNode('_flows/xiong_dev', 'xiong_dev')],
                    childrenByParent: { _flows: [dirNode('_flows/xiong_dev', 'xiong_dev')] },
                    recentFlowNodes: [recentFlow],
                };
            }
            return {
                groupId: 4,
                rootName: 'policy',
                parentPath: '_flows/xiong_dev',
                children: [recentFlow, flowNode('_flows/xiong_dev/other/flow.yaml', 'other')],
                childrenByParent: {
                    '_flows/xiong_dev': [
                        recentFlow,
                        flowNode('_flows/xiong_dev/other/flow.yaml', 'other'),
                    ],
                },
                recentFlowNodes: [],
            };
        });

        const { result } = renderHook(() => useOfflineRepoTree({
            groupId: 4,
            showError: vi.fn(),
        }));

        await act(async () => {
            await result.current.refreshRepoTree();
        });

        const beforeEntries = buildRepoTreeEntries(result.current.repoTree!.root, {
            recentFlowNodes: result.current.repoTree!.recentFlowNodes,
        });
        expect(beforeEntries.paths.filter((p) => p.startsWith('最近操作'))).toEqual([
            '最近操作/',
            '最近操作/xxxx',
        ]);
        expect(beforeEntries.paths).not.toContain('xiong_dev/xxxx');

        const initialRecentRef = result.current.repoTree?.recentFlowNodes;
        await act(async () => {
            await result.current.loadDirectoryChildren('_flows/xiong_dev');
        });

        expect(result.current.repoTree?.recentFlowNodes).toBe(initialRecentRef);
        expect(result.current.repoTree?.recentFlowNodes?.map((n) => n.path)).toEqual([
            '_flows/xiong_dev/xxxx/flow.yaml',
        ]);
        const afterEntries = buildRepoTreeEntries(result.current.repoTree!.root, {
            recentFlowNodes: result.current.repoTree!.recentFlowNodes,
        });
        expect(afterEntries.paths.filter((p) => p.startsWith('最近操作'))).toEqual([
            '最近操作/',
            '最近操作/xxxx',
        ]);
        expect(afterEntries.paths).toContain('xiong_dev/xxxx');
    });

    it('does not overwrite recentFlowNodes with empty lists from non-recent directory refreshes', async () => {
        const initialRecent = [flowNode('_flows/xiong_dev/xxxx/flow.yaml', 'xxxx')];
        const refreshedRecent = [flowNode('_flows/keep/flow.yaml', 'keep')];
        let rootRequests = 0;
        vi.mocked(getOfflineRepoTreeChildren).mockImplementation(async (_groupId, params): Promise<OfflineRepoTreeChildrenResponse> => {
            if (params?.parentPath === '_flows') {
                rootRequests += 1;
                return {
                    groupId: 4,
                    rootName: 'policy',
                    parentPath: '_flows',
                    children: [dirNode('_flows/xiong_dev', 'xiong_dev')],
                    childrenByParent: { _flows: [dirNode('_flows/xiong_dev', 'xiong_dev')] },
                    recentFlowNodes: rootRequests === 1 ? initialRecent : refreshedRecent,
                };
            }
            return {
                groupId: 4,
                rootName: 'policy',
                parentPath: params?.parentPath ?? '_flows/xiong_dev',
                children: [],
                childrenByParent: { [params?.parentPath ?? '_flows/xiong_dev']: [] },
                recentFlowNodes: [],
            };
        });

        const { result } = renderHook(() => useOfflineRepoTree({
            groupId: 4,
            showError: vi.fn(),
        }));

        await act(async () => {
            await result.current.refreshRepoTree();
            await result.current.loadDirectoryChildren('_flows/xiong_dev');
        });
        expect(result.current.repoTree?.recentFlowNodes).toEqual(initialRecent);

        await act(async () => {
            await result.current.refreshDirectories(['_flows', '_flows/xiong_dev']);
        });
        expect(result.current.repoTree?.recentFlowNodes).toEqual(refreshedRecent);

        await act(async () => {
            await result.current.refreshDirectories(['_flows/xiong_dev'], { includeRecent: false });
        });
        expect(result.current.repoTree?.recentFlowNodes).toEqual(refreshedRecent);
    });
});

import type { AxiosResponse, InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import request from '../utils/request';
import { REMOTE_GIT_REQUEST_TIMEOUT_MS } from './offline/shared';
import {
    commitOfflineCurrentFlow,
    commitOfflineRepo,
    getOfflineRepoStatus,
    pushOfflineCurrentFlow,
    pushOfflineRepo,
} from './offline/repo';
import { getOfflineFlowDocument, moveOfflineFlow, saveOfflineFlowDocument } from './offline/flows';
import { clearSelectedOfflineBranch, setSelectedOfflineBranch } from '../utils/offlineBranchStore';

describe('offline repo branch header pinning', () => {
    const originalAdapter = request.defaults.adapter;
    const seenConfigs: InternalAxiosRequestConfig[] = [];

    beforeEach(() => {
        seenConfigs.length = 0;
        clearSelectedOfflineBranch(1);
        request.defaults.adapter = async (config) => {
            seenConfigs.push(config);
            return {
                data: {
                    code: 200,
                    message: 'ok',
                    success: true,
                    data: { success: true, pushed: true, message: 'ok' },
                },
                status: 200,
                statusText: 'OK',
                headers: {},
                config,
            } as AxiosResponse;
        };
    });

    afterEach(() => {
        request.defaults.adapter = originalAdapter;
        clearSelectedOfflineBranch(1);
    });

    it('pins X-Offline-Branch to frozen branch A even when store/localStorage branch is B', async () => {
        setSelectedOfflineBranch(1, 'branch-B');

        await pushOfflineCurrentFlow(1, '_flows/a/flow.yaml', { branch: 'branch-A' });
        await commitOfflineCurrentFlow(1, '_flows/a/flow.yaml', 'commit A', {
            includePendingDeletions: true,
            branch: 'branch-A',
        });
        await pushOfflineRepo(1, { branch: 'branch-A' });
        await getOfflineRepoStatus(1, { branch: 'branch-A' });

        expect(seenConfigs).toHaveLength(4);
        for (const cfg of seenConfigs) {
            expect(cfg.headers.get('X-Offline-Branch')).toBe('branch-A');
        }
        const pushConfig = seenConfigs[0];
        expect(pushConfig.url).toBe('/api/v1/groups/1/offline/repo/push/flow');
        expect(pushConfig.timeout).toBe(REMOTE_GIT_REQUEST_TIMEOUT_MS);
        expect(JSON.parse(String(seenConfigs[1].data))).toMatchObject({
            flowPath: '_flows/a/flow.yaml',
            includePendingDeletions: true,
        });
    });

    it('pins document GET and repo commit to A while omitted options still inherit B', async () => {
        setSelectedOfflineBranch(1, 'B');
        await getOfflineFlowDocument(1, 'task', { branch: 'A' });
        await commitOfflineRepo(1, '保存', { branch: 'A' });
        await getOfflineFlowDocument(1, 'task');
        await commitOfflineRepo(1, '保存');
        expect(seenConfigs.map(c => c.headers.get('X-Offline-Branch'))).toEqual(['A', 'A', 'B', 'B']);
    });

    it('pins X-Offline-Branch on saveOfflineFlowDocument PUT when branch option is given', async () => {
        setSelectedOfflineBranch(1, 'branch-B');
        await saveOfflineFlowDocument(
            {
                groupId: 1,
                path: '_flows/a/flow.yaml',
                documentHash: 'h',
                documentUpdatedAt: 1,
                stages: [],
                edges: [],
                layout: {},
                runtimeTimezone: 'Asia/Shanghai',
            },
            { branch: 'branch-A' },
        );
        await saveOfflineFlowDocument({
            groupId: 1,
            path: '_flows/a/flow.yaml',
            documentHash: 'h',
            documentUpdatedAt: 1,
            stages: [],
            edges: [],
            layout: {},
            runtimeTimezone: 'Asia/Shanghai',
        });

        expect(seenConfigs).toHaveLength(2);
        expect(seenConfigs[0].headers.get('X-Offline-Branch')).toBe('branch-A');
        expect(seenConfigs[1].headers.get('X-Offline-Branch')).toBe('branch-B');
    });

    it('keeps interceptor branch injection unchanged when frozen branch is omitted', async () => {
        setSelectedOfflineBranch(1, 'branch-B');

        await pushOfflineCurrentFlow(1, '_flows/a/flow.yaml');
        await pushOfflineRepo(1);
        await commitOfflineCurrentFlow(1, '_flows/a/flow.yaml', 'commit B');
        await getOfflineRepoStatus(1);

        expect(seenConfigs).toHaveLength(4);
        for (const cfg of seenConfigs) {
            expect(cfg.headers.get('X-Offline-Branch')).toBe('branch-B');
        }
        expect(JSON.parse(String(seenConfigs[2].data))).toEqual({
            flowPath: '_flows/a/flow.yaml',
            message: 'commit B',
        });
    });

    it('writes commitSha and includePendingDeletions (including false) into push/flow body when given and keeps bare {flowPath} otherwise', async () => {
        setSelectedOfflineBranch(1, 'branch-B');
        await pushOfflineCurrentFlow(1, '_flows/a/flow.yaml', {
            branch: 'branch-A',
            commitSha: 'sha-abc123',
            includePendingDeletions: false,
        });
        await pushOfflineCurrentFlow(1, '_flows/a/flow.yaml', {
            branch: 'branch-A',
            commitSha: null,
            includePendingDeletions: true,
        });
        await pushOfflineCurrentFlow(1, '_flows/a/flow.yaml', { branch: 'branch-A' });
        await pushOfflineCurrentFlow(1, '_flows/a/flow.yaml');

        expect(seenConfigs).toHaveLength(4);
        expect(JSON.parse(String(seenConfigs[0].data))).toEqual({
            flowPath: '_flows/a/flow.yaml',
            commitSha: 'sha-abc123',
            includePendingDeletions: false,
        });
        expect(seenConfigs[0].headers.get('X-Offline-Branch')).toBe('branch-A');
        expect(JSON.parse(String(seenConfigs[1].data))).toEqual({
            flowPath: '_flows/a/flow.yaml',
            includePendingDeletions: true,
        });
        expect(JSON.parse(String(seenConfigs[2].data))).toEqual({ flowPath: '_flows/a/flow.yaml' });
        expect(JSON.parse(String(seenConfigs[3].data))).toEqual({ flowPath: '_flows/a/flow.yaml' });
    });

    it('pins X-Offline-Branch on moveOfflineFlow while omitted options still inherit interceptor branch', async () => {
        setSelectedOfflineBranch(1, 'other');
        const options = { branch: 'feature/frozen' };
        await getOfflineFlowDocument(1, 'a', options);
        await saveOfflineFlowDocument(
            {
                groupId: 1,
                path: 'a',
                documentHash: 'h',
                documentUpdatedAt: 1,
                stages: [],
                runtimeTimezone: 'UTC',
            },
            options,
        );
        await moveOfflineFlow(1, 'a', 'b', options);
        await getOfflineFlowDocument(1, 'b');
        expect(seenConfigs.map((cfg) => cfg.headers.get('X-Offline-Branch'))).toEqual([
            'feature/frozen',
            'feature/frozen',
            'feature/frozen',
            'other',
        ]);
    });
});

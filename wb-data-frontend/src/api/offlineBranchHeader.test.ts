import type { AxiosResponse, InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import request from '../utils/request';
import { REMOTE_GIT_REQUEST_TIMEOUT_MS } from './offline/shared';
import {
    commitOfflineCurrentFlow,
    getOfflineRepoStatus,
    pushOfflineCurrentFlow,
    pushOfflineRepo,
} from './offline/repo';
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
});

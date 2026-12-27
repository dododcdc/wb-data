import { expect, it } from 'vitest';
import request from '../utils/request';
import { clearSelectedOfflineBranch, setSelectedOfflineBranch } from '../utils/offlineBranchStore';
import { getOfflineFlowDocument, moveOfflineFlow, saveOfflineFlowDocument } from './offline/flows';

it('文档 GET、PUT 和改名显式冻结分支，未指定时仍走全局拦截器', async () => {
    const original = request.defaults.adapter;
    const branches: unknown[] = [];
    request.defaults.adapter = async config => {
        branches.push(config.headers['X-Offline-Branch']);
        return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, data: null } };
    };
    try {
        setSelectedOfflineBranch(1, 'other');
        const options = { branch: 'feature/frozen' };
        await getOfflineFlowDocument(1, 'a', options);
        await saveOfflineFlowDocument({ groupId: 1, path: 'a', documentHash: 'h', documentUpdatedAt: 1, stages: [], runtimeTimezone: 'UTC' }, options);
        await moveOfflineFlow(1, 'a', 'b', options);
        await getOfflineFlowDocument(1, 'b');
        expect(branches).toEqual(['feature/frozen', 'feature/frozen', 'feature/frozen', 'other']);
    } finally {
        clearSelectedOfflineBranch(1);
        request.defaults.adapter = original;
    }
});

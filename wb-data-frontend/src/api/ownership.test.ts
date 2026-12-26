import { describe, expect, it, vi, beforeEach } from 'vitest';

const requestMocks = vi.hoisted(() => ({
    get: vi.fn(),
    post: vi.fn(),
}));

vi.mock('../utils/request', () => ({
    default: requestMocks,
}));

import {
    getGroupMemberAssetSummary,
    getUserAssetSummary,
    handoverGroupMemberAssets,
    handoverUserAssets,
} from './ownership';

describe('ownership api paths', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('uses /api/v1 prefixed paths for group member and user asset handover endpoints', async () => {
        await getGroupMemberAssetSummary(4, 2);
        expect(requestMocks.get).toHaveBeenCalledWith('/api/v1/groups/4/settings/members/2/assets');

        await handoverGroupMemberAssets(4, 2, 1);
        expect(requestMocks.post).toHaveBeenCalledWith(
            '/api/v1/groups/4/settings/members/2/handover',
            { targetOwnerUserId: 1 },
        );

        await getUserAssetSummary(2);
        expect(requestMocks.get).toHaveBeenCalledWith('/api/v1/users/2/assets');

        await handoverUserAssets(2, [{ groupId: 4, targetOwnerUserId: 1 }]);
        expect(requestMocks.post).toHaveBeenCalledWith(
            '/api/v1/users/2/handover',
            { transfers: [{ groupId: 4, targetOwnerUserId: 1 }] },
        );
    });
});

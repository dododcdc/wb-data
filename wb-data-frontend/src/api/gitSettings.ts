import request from '../utils/request';
import { groupScopedPath } from './groupScoped';

export interface GitConfig {
    id: number;
    provider: string;
    username: string;
    tokenMasked: string;
    baseUrl: string;
}

export interface SaveGitConfigPayload {
    provider: string;
    username: string;
    token: string;
    baseUrl: string;
}

export interface GitSyncConfig {
    id: number;
    groupId: number;
    branch: string;
    envCode?: string;
    envName?: string;
    namespace: string;
    syncFlowId: string;
    enabled: boolean;
    lastSyncAt: string | null;
    lastSyncStatus: string | null;
    lastSyncMessage: string | null;
    lastDeployedSha: string | null;
    lastDeployedAt: string | null;
    deploymentEvidence: 'UNCONFIRMED' | 'CONFIRMED' | 'UNKNOWN';
}

export interface GitSyncConfigList {
    configs: GitSyncConfig[];
    availableBranches: string[];
    syncCron: string;
}

export interface AddAllGitSyncConfigsResponse {
    created: number;
    existing: number;
    configs: GitSyncConfig[];
}

export interface TriggerGitSyncResponse {
    id: number;
    executionId: string;
    status: string;
    triggeredAt: string | null;
}

const GIT_REMOTE_REQUEST_TIMEOUT_MS = 60_000;

export const getGitConfig = (groupId: number) => {
    return request.get<unknown, GitConfig | null>(groupScopedPath(groupId, '/git/config'));
};

export const saveGitConfig = (groupId: number, payload: SaveGitConfigPayload) => {
    return request.post(groupScopedPath(groupId, '/git/config'), payload, {
        headers: { 'Content-Type': 'application/json' },
    });
};

export const deleteGitConfig = (groupId: number) => {
    return request.delete<unknown, void>(groupScopedPath(groupId, '/git/config'));
};

export const testGitConnection = (groupId: number, payload: SaveGitConfigPayload) => {
    return request.post<unknown, string>(groupScopedPath(groupId, '/git/config/test'), payload, {
        timeout: GIT_REMOTE_REQUEST_TIMEOUT_MS,
        headers: { 'Content-Type': 'application/json' },
    });
};

export const getGitSyncConfigs = (groupId: number, options?: { includeBranches?: boolean }) => {
    const basePath = groupScopedPath(groupId, '/git/sync-config');
    const path = options?.includeBranches === false ? `${basePath}?includeBranches=false` : basePath;
    return request.get<unknown, GitSyncConfigList>(path);
};

export const createGitSyncConfig = (
    groupId: number,
    branch: string,
    options?: { envCode?: string; replaceExisting?: boolean },
) => {
    const body = options ? { branch, ...options } : { branch };
    return request.post<unknown, GitSyncConfig>(groupScopedPath(groupId, '/git/sync-config'), body, {
        headers: { 'Content-Type': 'application/json' },
    });
};

export const createAllGitSyncConfigs = (groupId: number) => {
    return request.post<unknown, AddAllGitSyncConfigsResponse>(groupScopedPath(groupId, '/git/sync-config/all-known-branches'));
};

export const updateGitSyncConfigStatus = (
    groupId: number,
    id: number,
    enabled: boolean,
    replaceExisting?: boolean,
) => {
    const body = replaceExisting === undefined ? { enabled } : { enabled, replaceExisting };
    return request.patch<unknown, GitSyncConfig>(groupScopedPath(groupId, `/git/sync-config/${id}/status`), body, {
        headers: { 'Content-Type': 'application/json' },
    });
};

export const updateGitSyncConfigEnv = (
    groupId: number,
    id: number,
    envCode: string,
    replaceExisting?: boolean,
) => {
    const body = replaceExisting === undefined ? { envCode } : { envCode, replaceExisting };
    return request.patch<unknown, GitSyncConfig>(groupScopedPath(groupId, `/git/sync-config/${id}/env`), body, {
        headers: { 'Content-Type': 'application/json' },
    });
};

export const triggerGitSyncConfig = (groupId: number, id: number) => {
    return request.post<unknown, TriggerGitSyncResponse>(
        groupScopedPath(groupId, `/git/sync-config/${id}/trigger`),
        undefined,
        { timeout: GIT_REMOTE_REQUEST_TIMEOUT_MS },
    );
};

export const deleteGitSyncConfig = (groupId: number, id: number) => {
    return request.delete<unknown, void>(groupScopedPath(groupId, `/git/sync-config/${id}`));
};

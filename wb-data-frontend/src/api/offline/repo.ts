import request from '../../utils/request';
import { groupScopedPath } from '../groupScoped';
import type { OwnerStatus } from '../groupSettings';
import { offlinePath, REMOTE_GIT_REQUEST_TIMEOUT_MS } from './shared';

export interface RemoteStatus {
    hasRemote: boolean;
    remoteUrl: string | null;
}

export interface PushResult {
    success?: boolean;
    pushed?: boolean;
    message?: string;
    branch?: string;
    afterSha?: string;
    syncTriggered?: boolean;
    warning?: string | null;
    remoteUrl?: string | null;
    remoteCreated?: boolean;
    remoteDeleted?: boolean;
}

export interface CommitResult {
    success: boolean;
    message: string;
    commitSha?: string | null;
    pendingDeletions?: string[];
    committedFiles?: string[];
}

export interface OfflineFlowCommitStatus {
    groupId: number;
    flowPath: string;
    dirty: boolean;
    ahead?: boolean;
}

export interface OfflineRepoStatus {
    groupId: number;
    repoPath: string;
    exists: boolean;
    gitInitialized: boolean;
    dirty: boolean;
    ahead: boolean;
    hasRemote: boolean;
    hasUpstream: boolean;
    branch: string | null;
    headCommitId: string | null;
    headCommitMessage: string | null;
    headCommitAt: string | null;
    /** Authoritative relative paths of uncommitted tracked deleted task files (present on updated backend). */
    pendingDeletions?: string[];
}

export interface OfflineBranchRequestOptions {
    branch?: string;
}

export type OfflineScheduleState = 'NONE' | 'DISABLED' | 'ENABLED';

export interface OfflineRepoTreeNode {
    id: string;
    kind: 'ROOT' | 'DIRECTORY' | 'FLOW';
    name: string;
    path: string;
    children: OfflineRepoTreeNode[];
    scheduleState: OfflineScheduleState;
    schedulePeriod: 'HOURLY' | 'DAILY' | 'WEEKLY' | 'MONTHLY' | 'YEARLY' | 'CUSTOM' | null;
    dependencyCount: number;
    ownerUserId?: number | null;
    ownerName?: string | null;
    ownerUsername?: string | null;
    ownerStatus?: OwnerStatus | null;
    hasChildren?: boolean;
}

export interface OfflineRepoTreeResponse {
    groupId: number;
    root: OfflineRepoTreeNode;
    recentFlowNodes?: OfflineRepoTreeNode[];
}

export interface OfflineRepoTreeChildrenResponse {
    groupId: number;
    rootName: string;
    parentPath: string;
    children: OfflineRepoTreeNode[];
    childrenByParent: Record<string, OfflineRepoTreeNode[]>;
    recentFlowNodes?: OfflineRepoTreeNode[];
}

export interface OfflineRepoTreeSearchResponse {
    groupId: number;
    root: OfflineRepoTreeNode;
    matchCount: number;
    truncated: boolean;
}

export interface OfflineRepoTreeChildrenParams {
    parentPath?: string;
    revealPath?: string;
    directoriesOnly?: boolean;
    includeRecent?: boolean;
}

export interface OfflineRepoTreeSearchParams {
    keyword?: string;
    ownerFilter?: string;
    directoriesOnly?: boolean;
    limit?: number;
}

export interface BranchItem {
    name: string;
    current: boolean;
    local: boolean;
    remote: boolean;
    remoteName: string | null;
    trackingBranch: string | null;
}

export interface BranchListResponse {
    branches: BranchItem[];
}

export interface SyncBranchResponse {
    sourceBranch: string;
    targetBranch: string;
    upToDate: boolean;
    headCommitId: string | null;
    message: string;
}

export interface DirtyWorkingTreeResponse {
    changedFlows: string[];
    changedFiles: string[];
    otherFileCount: number;
    changedFlowDetails?: DirtyFlowChange[];
}

export interface DirtyFlowChange {
    path: string;
    status: 'ADDED' | 'MODIFIED' | 'DELETED';
}

export const getOfflineRepoStatus = (groupId: number, options?: OfflineBranchRequestOptions) => {
    const url = offlinePath(groupId, '/repo/status');
    if (options?.branch) {
        return request.get<unknown, OfflineRepoStatus>(url, {
            headers: { 'X-Offline-Branch': options.branch },
        });
    }
    return request.get<unknown, OfflineRepoStatus>(url);
};

export const getOfflineRepoTree = (groupId: number) => {
    return request.get<unknown, OfflineRepoTreeResponse>(offlinePath(groupId, '/repo/tree'));
};

export const getOfflineRepoTreeChildren = (
    groupId: number,
    params?: OfflineRepoTreeChildrenParams,
) => {
    return request.get<unknown, OfflineRepoTreeChildrenResponse>(offlinePath(groupId, '/repo/tree/children'), {
        params,
    });
};

export const searchOfflineRepoTree = (
    groupId: number,
    params?: OfflineRepoTreeSearchParams,
) => {
    return request.get<unknown, OfflineRepoTreeSearchResponse>(offlinePath(groupId, '/repo/tree/search'), {
        params,
    });
};

export const getOfflineRepoRemote = (groupId: number, options?: OfflineBranchRequestOptions) => {
    const url = offlinePath(groupId, '/repo/remote');
    return options?.branch
        ? request.get<unknown, RemoteStatus>(url, { headers: { 'X-Offline-Branch': options.branch } })
        : request.get<unknown, RemoteStatus>(url);
};

export const commitOfflineCurrentFlow = (
    groupId: number,
    flowPath: string,
    message: string,
    options?: { includePendingDeletions?: boolean; branch?: string },
) => {
    return request.post<unknown, CommitResult>(
        offlinePath(groupId, '/repo/commit/flow'),
        {
            flowPath,
            message,
            ...(options?.includePendingDeletions !== undefined
                ? { includePendingDeletions: options.includePendingDeletions }
                : {}),
        },
        {
            headers: {
                'Content-Type': 'application/json',
                ...(options?.branch ? { 'X-Offline-Branch': options.branch } : {}),
            },
        }
    );
};

export const getOfflineFlowCommitStatus = (
    groupId: number,
    flowPath: string,
    options?: OfflineBranchRequestOptions,
) => {
    const url = `${offlinePath(groupId, '/repo/commit/flow/status')}?path=${encodeURIComponent(flowPath)}`;
    if (options?.branch) {
        return request.get<unknown, OfflineFlowCommitStatus>(url, {
            headers: { 'X-Offline-Branch': options.branch },
        });
    }
    return request.get<unknown, OfflineFlowCommitStatus>(url);
};

export const commitOfflineRepo = (groupId: number, message: string, options?: OfflineBranchRequestOptions) => {
    return request.post<unknown, CommitResult>(offlinePath(groupId, '/repo/commit'), { message }, {
        headers: {
            'Content-Type': 'application/json',
            ...(options?.branch ? { 'X-Offline-Branch': options.branch } : {}),
        },
    });
};

export const pushOfflineRepo = (groupId: number, options?: OfflineBranchRequestOptions) => {
    return request.post<unknown, PushResult>(offlinePath(groupId, '/repo/push'), {}, {
        timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
        headers: {
            'Content-Type': 'application/json',
            ...(options?.branch ? { 'X-Offline-Branch': options.branch } : {}),
        },
    });
};

export const pushOfflineCurrentFlow = (
    groupId: number,
    flowPath: string,
    options?: { branch?: string; commitSha?: string | null; includePendingDeletions?: boolean },
) => {
    return request.post<unknown, PushResult>(
        offlinePath(groupId, '/repo/push/flow'),
        {
            flowPath,
            ...(typeof options?.commitSha === 'string' && options.commitSha.trim()
                ? { commitSha: options.commitSha }
                : {}),
            ...(typeof options?.includePendingDeletions === 'boolean'
                ? { includePendingDeletions: options.includePendingDeletions }
                : {}),
        },
        {
            timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
            headers: {
                'Content-Type': 'application/json',
                ...(options?.branch ? { 'X-Offline-Branch': options.branch } : {}),
            },
        }
    );
};

export const rebuildOfflineRepo = (groupId: number) => {
    return request.post<unknown, PushResult>(offlinePath(groupId, '/repo/push/rebuild'), {}, {
        timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
        headers: { 'Content-Type': 'application/json' },
    });
};

export const createOfflineFolder = (groupId: number, path: string) => {
    return request.post<unknown, null>(offlinePath(groupId, '/repo/folder'), { path }, {
        headers: { 'Content-Type': 'application/json' },
    });
};

export const deleteOfflineFolder = (groupId: number, path: string) => {
    return request.delete(offlinePath(groupId, '/repo/folder'), {
        data: { path },
        headers: { 'Content-Type': 'application/json' },
    });
};

export const moveOfflineFolder = (groupId: number, path: string, newPath: string) => {
    return request.post(offlinePath(groupId, '/repo/folder/move'), { path, newPath }, {
        headers: { 'Content-Type': 'application/json' },
    });
};

export const testGitHubConnection = (groupId: number, provider: string, username: string, token: string, baseUrl: string, owner: string) => {
    return request.post<unknown, string>(groupScopedPath(groupId, '/git/config/test'), { provider, username, token, baseUrl, owner }, {
        timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
        headers: { 'Content-Type': 'application/json' },
    });
};

export const listBranches = (groupId: number) => {
    return request.get<unknown, BranchListResponse>(offlinePath(groupId, '/repo/branches'), {
        timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
    });
};

export const createBranch = (groupId: number, name: string, baseBranch: string) => {
    return request.post<unknown, null>(offlinePath(groupId, '/repo/branch'), { name, baseBranch }, {
        timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
        headers: { 'Content-Type': 'application/json' },
    });
};

export const switchBranch = (groupId: number, branch: string) => {
    return request.put<unknown, null>(offlinePath(groupId, '/repo/branch/switch'), { branch }, {
        timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
        headers: { 'Content-Type': 'application/json' },
    });
};

export const mergeBranch = (groupId: number, source: string, target: string) => {
    return request.post<unknown, null>(offlinePath(groupId, '/repo/branch/merge'), { source, target }, {
        timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
        headers: { 'Content-Type': 'application/json' },
    });
};

export const syncBranchFromMain = (groupId: number, targetBranch?: string) => {
    return request.post<unknown, SyncBranchResponse>(
        offlinePath(groupId, '/repo/branch/sync-main'),
        targetBranch ? { targetBranch } : {},
        {
            timeout: REMOTE_GIT_REQUEST_TIMEOUT_MS,
            headers: { 'Content-Type': 'application/json' },
        },
    );
};

export const deleteBranch = (groupId: number, name: string, force: boolean = false) => {
    return request.delete(offlinePath(groupId, '/repo/branch'), {
        data: { name, force },
        headers: { 'Content-Type': 'application/json' },
    });
};

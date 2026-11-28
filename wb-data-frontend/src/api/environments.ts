import request from '../utils/request';

export type RuntimeEnvironmentStatus = 'ACTIVE' | 'ARCHIVED';

export interface RuntimeEnvironment {
    id: number;
    code: string;
    name: string;
    description: string | null;
    isProd: boolean;
    isDefaultDebug: boolean;
    isBuiltin: boolean;
    status: RuntimeEnvironmentStatus;
    sortOrder: number;
    createdAt: string;
    updatedAt: string;
}

export interface CreateRuntimeEnvironmentRequest {
    code: string;
    name: string;
    description?: string | null;
    sortOrder?: number;
    isDefaultDebug?: boolean;
}

export interface UpdateRuntimeEnvironmentRequest {
    name: string;
    description?: string | null;
    sortOrder?: number;
    isDefaultDebug?: boolean;
}

export const listEnvironments = (status?: RuntimeEnvironmentStatus) =>
    request.get<unknown, RuntimeEnvironment[]>('/api/v1/environments', {
        params: status ? { status } : undefined,
    });

export const createSystemEnvironment = (data: CreateRuntimeEnvironmentRequest) =>
    request.post<unknown, RuntimeEnvironment>('/api/v1/system/environments', data);

export const updateSystemEnvironment = (id: number, data: UpdateRuntimeEnvironmentRequest) =>
    request.put<unknown, RuntimeEnvironment>(`/api/v1/system/environments/${id}`, data);

export const archiveSystemEnvironment = (id: number) =>
    request.post<unknown, RuntimeEnvironment>(`/api/v1/system/environments/${id}/archive`);

export const restoreSystemEnvironment = (id: number) =>
    request.post<unknown, RuntimeEnvironment>(`/api/v1/system/environments/${id}/restore`);

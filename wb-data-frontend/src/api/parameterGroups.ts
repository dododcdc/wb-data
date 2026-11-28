import request from '../utils/request';
import { groupScopedPath } from './groupScoped';
import type { PageResult } from './datasource';
import type { AssetOwnerSummary, OwnerStatus, TransferOwnerPayload, TransferOwnerResult } from './groupSettings';

export type ParameterGroupStatus = 'ACTIVE' | 'ARCHIVED';
export type ParameterValueSource = 'CONSTANT' | 'SYSTEM_TIME';
export type ParameterTimeBasis = 'PLANNED_TIME' | 'EXECUTION_START_TIME';
export type ParameterGroupScope = 'GLOBAL' | 'GROUP';
export type ParameterGroupVisibility = 'PRIVATE' | 'SHARED_GROUPS' | 'ALL_GROUPS';

export interface ParameterDefinition {
    id?: number;
    key: string;
    valueSource: ParameterValueSource;
    constantValue: string | null;
    envValues?: Record<string, string>;
    timeBasis: ParameterTimeBasis | null;
    format: string | null;
    offsetDays: number;
    description: string | null;
    sortOrder: number;
}

export interface ParameterGroupSummary {
    id: number;
    scope?: ParameterGroupScope;
    sourceGroupId?: number | null;
    sourceGroupName?: string | null;
    code: string;
    name: string;
    description: string | null;
    version: number;
    revision: number;
    status: ParameterGroupStatus;
    visibility?: ParameterGroupVisibility;
    sharedGroupCount?: number;
    parameterCount: number;
    ownerUserId?: number | null;
    ownerName?: string | null;
    ownerUsername?: string | null;
    ownerStatus?: OwnerStatus | null;
    createdBy: number;
    updatedBy: number;
    createdAt: string;
    updatedAt: string;
}

export interface ParameterGroup extends ParameterGroupSummary {
    sharedGroupIds?: number[];
    definitions: ParameterDefinition[];
}

export interface ParameterGroupListQuery {
    groupId: number;
    page?: number;
    size?: number;
    keyword?: string;
    status?: ParameterGroupStatus;
    ownerUserId?: number;
}

export interface CreateParameterGroupRequest {
    code: string;
    name: string;
    description: string | null;
    definitions: ParameterDefinition[];
    ownerUserId?: number | null;
}

export interface UpdateParameterGroupRequest {
    expectedRevision: number;
    name: string;
    description: string | null;
    definitions: ParameterDefinition[];
    ownerUserId?: number | null;
}

export interface ParameterPreviewRequest {
    executionStartTime: string | null;
    plannedTime: string | null;
    runtimeTimezone: string;
    overrides: Record<string, string>;
    envCode?: string;
}

export interface ParameterPreviewValue {
    key: string;
    valueSource: ParameterValueSource;
    timeBasis: ParameterTimeBasis | null;
    value: string;
    overridden: boolean;
    resolvedEnvCode?: string;
    fallbackToProd?: boolean;
}

export interface ParameterPreview {
    parameterGroupId: number;
    version: number;
    envCode?: string;
    runtimeTimezone: string;
    plannedTime: string | null;
    executionStartTime: string | null;
    values: ParameterPreviewValue[];
}

export interface GroupReferenceSummary {
    groupId: number;
    groupName: string;
    count: number;
    sampleFlows: string[];
}

export interface ParameterGroupReferences {
    totalCount: number;
    sampleFlows: string[];
    groupBreakdown?: GroupReferenceSummary[];
}

export interface ShareTargetGroup {
    id: number;
    name: string;
    description?: string | null;
    status?: string | null;
}

export interface ParameterGroupSharing {
    parameterGroupId: number;
    visibility: ParameterGroupVisibility;
    sharedGroupIds: number[];
    sharedGroups: ShareTargetGroup[];
}

export interface UpdateParameterGroupSharingRequest {
    visibility: ParameterGroupVisibility;
    sharedGroupIds: number[];
}

const parameterGroupPath = (groupId: number, suffix = '') =>
    groupScopedPath(groupId, `/parameter-groups${suffix}`);

export const getParameterGroupPage = ({ groupId, ...params }: ParameterGroupListQuery) =>
    request.get<unknown, PageResult<ParameterGroupSummary>>(parameterGroupPath(groupId), { params });

export const getSharedParameterGroups = ({ groupId, ...params }: {
    groupId: number;
    page?: number;
    size?: number;
    keyword?: string;
    status?: ParameterGroupStatus;
}) => request.get<unknown, PageResult<ParameterGroupSummary>>(parameterGroupPath(groupId, '/shared'), { params });

export const getAvailableParameterGroups = ({ groupId, ...params }: {
    groupId: number;
    page?: number;
    size?: number;
    keyword?: string;
    scope?: 'ALL' | 'GROUP' | 'SHARED' | 'GLOBAL';
}) => request.get<unknown, PageResult<ParameterGroupSummary>>(parameterGroupPath(groupId, '/available'), { params });

export const getShareTargetGroups = (groupId: number) =>
    request.get<unknown, ShareTargetGroup[]>(parameterGroupPath(groupId, '/share-targets'));

export const getParameterGroup = (groupId: number, id: number) =>
    request.get<unknown, ParameterGroup>(parameterGroupPath(groupId, `/${id}`));

export const createParameterGroup = (groupId: number, data: CreateParameterGroupRequest) =>
    request.post<unknown, ParameterGroup>(parameterGroupPath(groupId), data);

export const updateParameterGroup = (groupId: number, id: number, data: UpdateParameterGroupRequest) =>
    request.put<unknown, ParameterGroup>(parameterGroupPath(groupId, `/${id}`), data);

export const archiveParameterGroup = (groupId: number, id: number) =>
    request.post<unknown, ParameterGroup>(parameterGroupPath(groupId, `/${id}/archive`));

export const restoreParameterGroup = (groupId: number, id: number) =>
    request.post<unknown, ParameterGroup>(parameterGroupPath(groupId, `/${id}/restore`));

export const getParameterGroupSharing = (groupId: number, id: number) =>
    request.get<unknown, ParameterGroupSharing>(parameterGroupPath(groupId, `/${id}/sharing`));

export const updateParameterGroupSharing = (
    groupId: number,
    id: number,
    data: UpdateParameterGroupSharingRequest,
) => request.put<unknown, ParameterGroupSharing>(parameterGroupPath(groupId, `/${id}/sharing`), data);

export const getParameterGroupReferences = (groupId: number, id: number) =>
    request.get<unknown, ParameterGroupReferences>(parameterGroupPath(groupId, `/${id}/references`));

export const previewParameterGroup = (groupId: number, id: number, data: ParameterPreviewRequest) =>
    request.post<unknown, ParameterPreview>(parameterGroupPath(groupId, `/${id}/preview`), data);

export const getParameterGroupOwners = (groupId: number) =>
    request.get<unknown, AssetOwnerSummary[]>(parameterGroupPath(groupId, '/owners'));

export const transferParameterGroupOwner = (groupId: number, data: TransferOwnerPayload) =>
    request.post<unknown, TransferOwnerResult>(parameterGroupPath(groupId, '/transfer-owner'), data);

export const getSystemParameterGroupPage = (params: {
    page?: number;
    size?: number;
    keyword?: string;
    status?: ParameterGroupStatus;
}) => request.get<unknown, PageResult<ParameterGroupSummary>>('/api/v1/system/parameter-groups', { params });

export const getSystemParameterGroup = (id: number) =>
    request.get<unknown, ParameterGroup>(`/api/v1/system/parameter-groups/${id}`);

export const createSystemParameterGroup = (data: CreateParameterGroupRequest) =>
    request.post<unknown, ParameterGroup>('/api/v1/system/parameter-groups', data);

export const updateSystemParameterGroup = (id: number, data: UpdateParameterGroupRequest) =>
    request.put<unknown, ParameterGroup>(`/api/v1/system/parameter-groups/${id}`, data);

export const archiveSystemParameterGroup = (id: number) =>
    request.post<unknown, ParameterGroup>(`/api/v1/system/parameter-groups/${id}/archive`);

export const restoreSystemParameterGroup = (id: number) =>
    request.post<unknown, ParameterGroup>(`/api/v1/system/parameter-groups/${id}/restore`);

export const getSystemParameterGroupReferences = (id: number) =>
    request.get<unknown, ParameterGroupReferences>(`/api/v1/system/parameter-groups/${id}/references`);

export const previewSystemParameterGroup = (id: number, data: ParameterPreviewRequest) =>
    request.post<unknown, ParameterPreview>(`/api/v1/system/parameter-groups/${id}/preview`, data);

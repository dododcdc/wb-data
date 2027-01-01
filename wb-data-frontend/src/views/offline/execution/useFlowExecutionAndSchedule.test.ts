import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { act, renderHook } from '@testing-library/react';
import type { Edge, Node } from '@xyflow/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { OfflineFlowDocument } from '../../../api/offline';
import type { FlowDraftSession } from '../draft/flowDraftController';
import { useFlowExecutionAndSchedule } from './useFlowExecutionAndSchedule';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        createOfflineDocumentDebugExecution: vi.fn(),
        getOfflineExecution: vi.fn(),
        getOfflineSchedule: vi.fn(),
        listOfflineExecutions: vi.fn(),
        stopAllOfflineExecutions: vi.fn(),
        stopOfflineExecution: vi.fn(),
    };
});

function makeDocument(): OfflineFlowDocument {
    return {
        groupId: 1,
        path: '_flows/jack/test/flow.yaml',
        flowId: 'test',
        namespace: 'g1-main',
        documentHash: 'hash',
        documentUpdatedAt: 1,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [{
            stageId: 'stage_1',
            parallel: false,
            nodes: [{
                taskId: 'shell_node_1',
                kind: 'SHELL',
                scriptContent: 'echo hello',
                scriptPath: 'scripts/jack/test/shell_node_1.sh',
            }],
        }],
        edges: [],
        layout: {},
    };
}

function makeSession(document = makeDocument()): FlowDraftSession {
    return {
        path: document.path,
        baseDocument: document,
        workingDraft: document,
        selectedNodeId: 'shell_node_1',
        selectedTaskIds: ['shell_node_1'],
        conflict: null,
    };
}

function renderExecutionAndSchedule(overrides: Partial<Parameters<typeof useFlowExecutionAndSchedule>[0]> = {}) {
    const document = makeDocument();
    const params = {
        groupId: 1,
        activeFlowPath: document.path,
        draftSession: makeSession(document),
        flowDocument: document,
        selectedTaskIds: ['shell_node_1'],
        nodeEditorOpen: false,
        defaultTimezone: 'Asia/Singapore',
        canvasNodesRef: { current: [] as Node[] },
        canvasEdgesRef: { current: [] as Edge[] },
        setDraftSession: vi.fn(),
        showFeedback: vi.fn(),
        ...overrides,
    };
    return {
        params,
        ...renderHook(() => useFlowExecutionAndSchedule(params)),
    };
}

describe('useFlowExecutionAndSchedule', () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    it('loads schedule from the draft before reading the backend', async () => {
        const offlineApi = await import('../../../api/offline');
        const document: OfflineFlowDocument = {
            ...makeDocument(),
            schedule: {
                cron: '* * * * *',
                timezone: 'Asia/Singapore',
                enabled: true,
                period: 'CUSTOM',
            },
        };
        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(document),
            flowDocument: document,
        });

        await act(async () => {
            await result.current.loadScheduleSnapshot(document.path);
        });

        expect(offlineApi.getOfflineSchedule).not.toHaveBeenCalled();
        expect(result.current.schedule?.cron).toBe('* * * * *');
        expect(result.current.schedule?.enabled).toBe(true);
    });

    it('clears the previous cron before the next Flow schedule finishes loading', async () => {
        const offlineApi = await import('../../../api/offline');
        const nextPath = '_flows/jack/next/flow.yaml';
        let resolveSchedule: ((value: Awaited<ReturnType<typeof offlineApi.getOfflineSchedule>>) => void) | undefined;
        vi.mocked(offlineApi.getOfflineSchedule).mockImplementation(() => new Promise((resolve) => {
            resolveSchedule = resolve;
        }));
        const { result } = renderExecutionAndSchedule({
            activeFlowPath: nextPath,
            draftSession: makeSession({ ...makeDocument(), path: nextPath }),
        });

        act(() => {
            result.current.setScheduleCron('0 5 * * *');
        });

        let loadPromise: Promise<void> | undefined;
        act(() => {
            loadPromise = result.current.loadScheduleSnapshot(nextPath);
        });

        expect(result.current.scheduleCron).toBe('');

        await act(async () => {
            resolveSchedule?.({
                groupId: 1,
                path: nextPath,
                triggerId: 'schedule',
                cron: '0 7 * * *',
                timezone: 'Asia/Shanghai',
                enabled: false,
                period: 'DAILY',
                contentHash: 'hash-next',
                fileUpdatedAt: 2,
            });
            await loadPromise;
        });

        expect(result.current.scheduleCron).toBe('0 7 * * *');
    });

    it('does not keep the previous cron when schedule loading fails', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.getOfflineSchedule).mockRejectedValue(new Error('schedule unavailable'));
        const { result } = renderExecutionAndSchedule();

        act(() => {
            result.current.setScheduleCron('0 5 * * *');
        });

        await act(async () => {
            await result.current.loadScheduleSnapshot('_flows/jack/test/flow.yaml');
        });

        expect(result.current.scheduleCron).toBe('');
    });

    it('does not reuse a different Flow draft schedule when switching flows', async () => {
        const offlineApi = await import('../../../api/offline');
        const previousDocument: OfflineFlowDocument = {
            ...makeDocument(),
            path: '_flows/jack/codex_flow_jack_2153/flow.yaml',
            flowId: 'codex_flow_jack_2153',
            schedule: {
                cron: '* * * * *',
                timezone: 'Asia/Singapore',
                enabled: true,
                period: 'CUSTOM',
            },
        };
        const nextPath = '_flows/codex_flow_session_2140/flow.yaml';
        vi.mocked(offlineApi.getOfflineSchedule).mockResolvedValue({
            groupId: 1,
            path: nextPath,
            triggerId: 'schedule',
            cron: '* * * * *',
            timezone: 'Asia/Singapore',
            enabled: false,
            period: 'CUSTOM',
            contentHash: 'hash-next',
            fileUpdatedAt: 2,
        });
        const { result } = renderExecutionAndSchedule({
            activeFlowPath: nextPath,
            draftSession: makeSession(previousDocument),
            flowDocument: previousDocument,
        });

        await act(async () => {
            await result.current.loadScheduleSnapshot(nextPath);
        });

        expect(offlineApi.getOfflineSchedule).toHaveBeenCalledWith(1, nextPath);
        expect(result.current.schedule?.path).toBe(nextPath);
        expect(result.current.schedule?.enabled).toBe(false);
    });

    it('toggles schedule by updating the draft without calling the schedule API', async () => {
        const offlineApi = await import('../../../api/offline');
        const { result, params } = renderExecutionAndSchedule();

        act(() => {
            result.current.setScheduleCron('* * * * *');
        });
        await act(async () => {
            await result.current.toggleSchedule(true);
        });

        expect(offlineApi.getOfflineSchedule).not.toHaveBeenCalled();
        expect(params.setDraftSession).toHaveBeenCalledWith(expect.objectContaining({
            workingDraft: expect.objectContaining({
                schedule: {
                    cron: '* * * * *',
                    timezone: 'Asia/Shanghai',
                    enabled: true,
                    period: 'DAILY',
                    retryEnabled: false,
                    retryCount: null,
                    retryIntervalMinutes: null,
                },
            }),
        }));
    });

    it('regenerates cron when the schedule period changes', async () => {
        const { result } = renderExecutionAndSchedule();

        act(() => {
            result.current.setScheduleCron('30 6 * * *');
        });
        act(() => {
            result.current.changeSchedulePeriod('HOURLY');
        });

        expect(result.current.schedulePeriod).toBe('HOURLY');
        expect(result.current.scheduleCron).toBe('30 * * * *');

        act(() => {
            result.current.changeSchedulePeriod('CUSTOM');
        });

        expect(result.current.schedulePeriod).toBe('CUSTOM');
        expect(result.current.scheduleCron).toBe('30 * * * *');
    });

    it('builds cron from explicit parts when provided', async () => {
        const { result } = renderExecutionAndSchedule();

        act(() => {
            result.current.changeSchedulePeriod('WEEKLY', { minute: 30, hour: 6, dayOfMonth: 1, dayOfWeek: 5, month: 1 });
        });

        expect(result.current.schedulePeriod).toBe('WEEKLY');
        expect(result.current.scheduleCron).toBe('30 6 * * 5');
    });

    it('stages schedule auto-retry settings when enabled and clears values when disabled', async () => {
        const { result, params } = renderExecutionAndSchedule();

        act(() => {
            result.current.setScheduleCron('0 2 * * *');
            result.current.changeScheduleRetry({
                retryEnabled: true,
                retryCount: 4,
                retryIntervalMinutes: 15,
            });
        });
        await act(async () => {
            await result.current.stageSchedule();
        });

        expect(params.setDraftSession).toHaveBeenLastCalledWith(expect.objectContaining({
            workingDraft: expect.objectContaining({
                schedule: {
                    cron: '0 2 * * *',
                    timezone: 'Asia/Shanghai',
                    enabled: false,
                    period: 'DAILY',
                    retryEnabled: true,
                    retryCount: 4,
                    retryIntervalMinutes: 15,
                },
            }),
        }));

        act(() => {
            result.current.changeScheduleRetry({ retryEnabled: false });
        });
        await act(async () => {
            await result.current.stageSchedule();
        });

        expect(params.setDraftSession).toHaveBeenLastCalledWith(expect.objectContaining({
            workingDraft: expect.objectContaining({
                schedule: {
                    cron: '0 2 * * *',
                    timezone: 'Asia/Shanghai',
                    enabled: false,
                    period: 'DAILY',
                    retryEnabled: false,
                    retryCount: null,
                    retryIntervalMinutes: null,
                },
            }),
        }));
    });

    it('rejects enabling schedule when cron is invalid', async () => {
        const { result, params } = renderExecutionAndSchedule();

        act(() => {
            result.current.setScheduleCron('not a cron');
        });
        await act(async () => {
            await result.current.toggleSchedule(true);
        });

        expect(params.setDraftSession).not.toHaveBeenCalled();
        expect(params.showFeedback).toHaveBeenCalledWith({
            tone: 'error',
            title: 'Cron 表达式无效，无法开启调度',
            detail: '',
        });
    });

    it('allows disabling schedule even when cron is invalid', async () => {
        const { result, params } = renderExecutionAndSchedule();

        act(() => {
            result.current.setScheduleCron('%%%');
        });
        await act(async () => {
            await result.current.toggleSchedule(false);
        });

        expect(params.setDraftSession).toHaveBeenCalled();
        expect(params.showFeedback).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'success',
            title: '调度关闭已暂存',
        }));
    });

    it('executes with the current draft document and selected nodes', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.createOfflineDocumentDebugExecution).mockResolvedValue({
            executionId: 'exec-1',
            mode: 'DRAFT_SELECTED',
            flowPath: '_flows/jack/test/flow.yaml',
            sourceRevision: 'draft',
            status: 'CREATED',
            createdAt: '2026-07-04T00:00:00Z',
        });
        vi.mocked(offlineApi.listOfflineExecutions).mockResolvedValue([]);
        const { result } = renderExecutionAndSchedule();

        await act(async () => {
            await result.current.execute();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledWith(expect.objectContaining({
            groupId: 1,
            flowPath: '_flows/jack/test/flow.yaml',
            selectedTaskIds: ['shell_node_1'],
        }));
        expect(result.current.executionDialogOpen).toBe(true);
    });

    it('asks for planned time whenever the Flow defines a planned-time parameter', async () => {
        const offlineApi = await import('../../../api/offline');
        const document: OfflineFlowDocument = {
            ...makeDocument(),
            schedule: { cron: '0 2 * * *', timezone: 'Asia/Shanghai', enabled: true, period: 'DAILY' },
            parameterBinding: {
                parameterGroupId: 12,
                code: 'daily_common',
                name: '日常参数',
                boundVersion: 3,
                currentVersion: 3,
                status: 'CURRENT',
                definitions: [{
                    key: 'v_day',
                    valueSource: 'SYSTEM_TIME',
                    format: 'yyyyMMdd',
                    offsetDays: 0,
                    timeBasis: 'PLANNED_TIME',
                    sortOrder: 0,
                }],
            },
            stages: [{
                stageId: 'stage_1',
                parallel: false,
                nodes: [{
                    taskId: 'query',
                    kind: 'SQL',
                    scriptContent: 'select 1',
                    scriptPath: 'scripts/query.sql',
                    dataSourceId: 1,
                    dataSourceType: 'MYSQL',
                }],
            }],
        };
        vi.mocked(offlineApi.createOfflineDocumentDebugExecution).mockResolvedValue({
            executionId: 'exec-planned',
            mode: 'DRAFT_SELECTED',
            flowPath: document.path,
            sourceRevision: 'draft',
            status: 'CREATED',
            createdAt: '2026-08-16T00:00:00Z',
        });
        vi.mocked(offlineApi.listOfflineExecutions).mockResolvedValue([]);
        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(document),
            flowDocument: document,
            selectedTaskIds: ['query'],
        });

        await act(async () => {
            await result.current.execute();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).not.toHaveBeenCalled();
        expect(result.current.executionContextDialogOpen).toBe(true);
        expect(result.current.executionTimeRequirement.timezone).toBe('Asia/Shanghai');
        expect(result.current.plannedTime).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/);

        act(() => result.current.setPlannedTime('2026-01-01T02:00'));
        await act(async () => {
            await result.current.confirmExecution();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledWith(
            expect.objectContaining({ plannedTime: '2026-01-01T02:00' }),
        );
        expect(result.current.executionContextDialogOpen).toBe(false);
    });

    it('opens parameter settings for constant-only parameters without requiring planned time', async () => {
        const offlineApi = await import('../../../api/offline');
        const document: OfflineFlowDocument = {
            ...makeDocument(),
            parameterBinding: {
                parameterGroupId: 12,
                code: 'daily_common',
                name: '日常参数',
                boundVersion: 3,
                currentVersion: 3,
                status: 'CURRENT',
                definitions: [{
                    key: 'tenant_name',
                    valueSource: 'CONSTANT',
                    constantValue: 'tom',
                    offsetDays: 0,
                    sortOrder: 0,
                }],
            },
        };
        vi.mocked(offlineApi.createOfflineDocumentDebugExecution).mockResolvedValue({
            executionId: 'exec-constant',
            mode: 'DRAFT_SELECTED',
            flowPath: document.path,
            sourceRevision: 'draft',
            status: 'CREATED',
            createdAt: '2026-08-16T00:00:00Z',
        });
        vi.mocked(offlineApi.listOfflineExecutions).mockResolvedValue([]);
        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(document),
            flowDocument: document,
        });

        await act(async () => {
            await result.current.execute();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).not.toHaveBeenCalled();
        expect(result.current.executionContextDialogOpen).toBe(true);
        expect(result.current.executionTimeRequirement.requiresPlannedTime).toBe(false);

        act(() => result.current.setParameterOverrides({ tenant_name: '' }));
        await act(async () => {
            await result.current.confirmExecution();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledWith(
            expect.objectContaining({ parameterOverrides: { tenant_name: '' } }),
        );
    });

    it('discards parameter overrides when the execution context dialog is cancelled', async () => {
        const document: OfflineFlowDocument = {
            ...makeDocument(),
            parameterBinding: {
                parameterGroupId: 12,
                code: 'daily_common',
                name: '日常参数',
                boundVersion: 3,
                currentVersion: 3,
                status: 'CURRENT',
                definitions: [{
                    key: 'tenant_name',
                    valueSource: 'CONSTANT',
                    constantValue: 'tom',
                    offsetDays: 0,
                    sortOrder: 0,
                }],
            },
        };
        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(document),
            flowDocument: document,
        });

        await act(async () => {
            await result.current.execute();
        });
        act(() => {
            result.current.setParameterOverrides({ tenant_name: 'override' });
        });
        act(() => {
            result.current.setExecutionContextDialogOpen(false);
        });

        expect(result.current.parameterOverrides).toEqual({});

        await act(async () => {
            await result.current.execute();
        });

        expect(result.current.executionContextDialogOpen).toBe(true);
        expect(result.current.parameterOverrides).toEqual({});
    });

    it('includes saved transfer configuration when debugging a selected transfer node', async () => {
        const offlineApi = await import('../../../api/offline');
        const transfer = {
            source: { dataSourceId: 11, dataSourceType: 'MYSQL' as const, table: 'orders' },
            target: { dataSourceId: 12, dataSourceType: 'HIVE' as const, table: 'dwd_orders', writeMode: 'append' as const },
            fieldMappings: [{ target: 'order_id', kind: 'source_field' as const, source: 'id' }],
            partitions: [],
        };
        const document = {
            ...makeDocument(),
            stages: [{
                stageId: 'stage_1',
                parallel: false,
                nodes: [{ taskId: 'transfer_orders', kind: 'TRANSFER' as const, transfer }],
            }],
        };
        vi.mocked(offlineApi.createOfflineDocumentDebugExecution).mockResolvedValue({
            executionId: 'exec-transfer',
            mode: 'DRAFT_SELECTED',
            flowPath: document.path,
            sourceRevision: 'draft',
            status: 'CREATED',
            createdAt: '2026-07-04T00:00:00Z',
        });
        vi.mocked(offlineApi.listOfflineExecutions).mockResolvedValue([]);
        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(document),
            flowDocument: document,
            selectedTaskIds: ['transfer_orders'],
        });

        await act(async () => {
            await result.current.execute();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledWith(expect.objectContaining({
            selectedTaskIds: ['transfer_orders'],
            stages: [expect.objectContaining({
                nodes: [expect.objectContaining({
                    taskId: 'transfer_orders',
                    kind: 'TRANSFER',
                    transfer,
                })],
            })],
        }));
    });

    it('guards loadExecutionDetail against out-of-order responses and stale rejections', async () => {
        const offlineApi = await import('../../../api/offline');
        const makeDetail = (executionId: string, status: string) => ({
            executionId,
            mode: 'DEBUG' as const,
            flowPath: '_flows/jack/test/flow.yaml',
            requestedBy: 1,
            branch: 'main',
            sourceRevision: 'rev',
            status,
            createdAt: '2026-07-04T00:00:00Z',
            startDate: '2026-07-04T00:00:00Z',
            endDate: '2026-07-04T00:00:01Z',
            taskRuns: [],
            parameterResolutionStatus: 'NONE' as const,
            parameters: [],
        });

        let resolveFirst!: (value: ReturnType<typeof makeDetail>) => void;
        let resolveSecond!: (value: ReturnType<typeof makeDetail>) => void;
        let rejectStale!: (reason?: unknown) => void;
        let resolveThird!: (value: ReturnType<typeof makeDetail>) => void;

        vi.mocked(offlineApi.getOfflineExecution)
            .mockImplementationOnce(() => new Promise((res) => { resolveFirst = res; }))
            .mockImplementationOnce(() => new Promise((res) => { resolveSecond = res; }))
            .mockImplementationOnce(() => new Promise((_res, rej) => { rejectStale = rej; }))
            .mockImplementationOnce(() => new Promise((res) => { resolveThird = res; }));

        const { result, params } = renderExecutionAndSchedule();

        let p1!: Promise<void>;
        let p2!: Promise<void>;
        act(() => {
            p1 = result.current.loadExecutionDetail('exec-1');
            p2 = result.current.loadExecutionDetail('exec-2');
        });

        await act(async () => {
            resolveSecond(makeDetail('exec-2', 'SUCCESS'));
            await p2;
        });
        expect(result.current.activeExecutionId).toBe('exec-2');
        expect(result.current.executionDetail?.executionId).toBe('exec-2');

        await act(async () => {
            resolveFirst(makeDetail('exec-1', 'FAILED'));
            await p1;
        });
        expect(result.current.activeExecutionId).toBe('exec-2');
        expect(result.current.executionDetail?.executionId).toBe('exec-2');
        expect(result.current.executionDetailError).toBeNull();

        let p3!: Promise<void>;
        let p4!: Promise<void>;
        act(() => {
            p3 = result.current.loadExecutionDetail('exec-stale-fail');
            p4 = result.current.loadExecutionDetail('exec-3');
        });

        await act(async () => {
            resolveThird(makeDetail('exec-3', 'SUCCESS'));
            await p4;
        });
        await act(async () => {
            rejectStale(new Error('stale boom'));
            await p3;
        });

        expect(result.current.activeExecutionId).toBe('exec-3');
        expect(result.current.executionDetail?.executionId).toBe('exec-3');
        expect(result.current.executionDetailError).toBeNull();
        expect(params.showFeedback).not.toHaveBeenCalled();
    });

    it('guards refreshExecutions against out-of-order list responses', async () => {
        const offlineApi = await import('../../../api/offline');
        const makeItem = (executionId: string) => ({
            executionId,
            flowPath: '_flows/jack/test/flow.yaml',
            displayName: executionId,
            requestedBy: 1,
            mode: 'DEBUG',
            status: 'SUCCESS',
            triggerType: 'MANUAL',
            startDate: '2026-07-04T00:00:00Z',
            endDate: '2026-07-04T00:00:01Z',
            durationMs: 1000,
            sourceRevision: 'rev',
        });
        const makeDetail = (executionId: string) => ({
            executionId,
            mode: 'DEBUG' as const,
            flowPath: '_flows/jack/test/flow.yaml',
            requestedBy: 1,
            branch: 'main',
            sourceRevision: 'rev',
            status: 'SUCCESS',
            createdAt: '2026-07-04T00:00:00Z',
            startDate: '2026-07-04T00:00:00Z',
            endDate: '2026-07-04T00:00:01Z',
            taskRuns: [],
            parameterResolutionStatus: 'NONE' as const,
            parameters: [],
        });

        let resolveFirstList!: (value: ReturnType<typeof makeItem>[]) => void;
        let resolveSecondList!: (value: ReturnType<typeof makeItem>[]) => void;

        vi.mocked(offlineApi.listOfflineExecutions)
            .mockImplementationOnce(() => new Promise((res) => { resolveFirstList = res; }))
            .mockImplementationOnce(() => new Promise((res) => { resolveSecondList = res; }));
        vi.mocked(offlineApi.getOfflineExecution).mockImplementation(async (_groupId, id) => makeDetail(id));

        const { result } = renderExecutionAndSchedule();

        let p1!: Promise<void>;
        let p2!: Promise<void>;
        act(() => {
            p1 = result.current.refreshExecutions(null, null);
            p2 = result.current.refreshExecutions(null, 1);
        });

        await act(async () => {
            resolveSecondList([makeItem('exec-filtered')]);
            await p2;
        });
        expect(result.current.executions.map((item) => item.executionId)).toEqual(['exec-filtered']);
        expect(result.current.executionDetail?.executionId).toBe('exec-filtered');

        await act(async () => {
            resolveFirstList([makeItem('exec-stale-all')]);
            await p1;
        });
        expect(result.current.executions.map((item) => item.executionId)).toEqual(['exec-filtered']);
        expect(result.current.executionDetail?.executionId).toBe('exec-filtered');
    });

    it('fetches executions exactly once per user filter toggle when dialog is open', async () => {
        const offlineApi = await import('../../../api/offline');
        vi.mocked(offlineApi.listOfflineExecutions).mockResolvedValue([]);

        const { result } = renderExecutionAndSchedule();

        await act(async () => {
            result.current.openExecutionDialog();
            await Promise.resolve();
        });
        expect(offlineApi.listOfflineExecutions).toHaveBeenCalledTimes(1);

        await act(async () => {
            result.current.setExecutionRequestedByFilter(1);
            await Promise.resolve();
        });
        expect(offlineApi.listOfflineExecutions).toHaveBeenCalledTimes(2);
        expect(offlineApi.listOfflineExecutions).toHaveBeenLastCalledWith(1, '_flows/jack/test/flow.yaml', 1);

        await act(async () => {
            result.current.setExecutionRequestedByFilter(null);
            await Promise.resolve();
        });
        expect(offlineApi.listOfflineExecutions).toHaveBeenCalledTimes(3);
        expect(offlineApi.listOfflineExecutions).toHaveBeenLastCalledWith(1, '_flows/jack/test/flow.yaml', null);

        const dialogsSource = readFileSync(
            resolve(process.cwd(), 'src/views/offline/OfflineWorkbenchDialogs.tsx'),
            'utf8',
        );
        const filterHandlerMatch = dialogsSource.match(/onRequestedByFilterChange=\{\(requestedBy\) => \{([\s\S]*?)\}\}/);
        expect(filterHandlerMatch?.[1]).toContain('setExecutionRequestedByFilter(requestedBy)');
        expect(filterHandlerMatch?.[1]).not.toContain('refreshExecutions');
    });

    it('waits for an in-flight autosave and sends the refreshed documentHash before debugging', async () => {
        const offlineApi = await import('../../../api/offline');
        const initialDoc = { ...makeDocument(), documentHash: 'hash-v1', documentUpdatedAt: 100 };
        let latestDoc = initialDoc;
        let resolveSave: (() => void) | undefined;
        const waitForInFlightSave = vi.fn(() => new Promise<void>((resolve) => {
            resolveSave = () => {
                latestDoc = { ...initialDoc, documentHash: 'hash-v2', documentUpdatedAt: 200 };
                resolve();
            };
        }));
        vi.mocked(offlineApi.createOfflineDocumentDebugExecution).mockResolvedValue({
            executionId: 'exec-fresh',
            status: 'CREATED',
        } as Awaited<ReturnType<typeof offlineApi.createOfflineDocumentDebugExecution>>);
        vi.mocked(offlineApi.listOfflineExecutions).mockResolvedValue([]);

        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(initialDoc),
            flowDocument: initialDoc,
            waitForInFlightSave,
            getLatestFlowDocument: () => latestDoc,
        });

        let execPromise: Promise<void> | undefined;
        act(() => {
            execPromise = result.current.execute();
        });
        expect(waitForInFlightSave).toHaveBeenCalledTimes(1);
        expect(offlineApi.createOfflineDocumentDebugExecution).not.toHaveBeenCalled();

        await act(async () => {
            resolveSave?.();
            await execPromise;
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledTimes(1);
        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledWith(expect.objectContaining({
            documentHash: 'hash-v2',
            documentUpdatedAt: 200,
        }));
    });

    it('retries debug execution once after a 409 conflict caused by a concurrent autosave', async () => {
        const offlineApi = await import('../../../api/offline');
        const { AxiosError } = await import('axios');
        const initialDoc = { ...makeDocument(), documentHash: 'hash-v1', documentUpdatedAt: 100 };
        let latestDoc = initialDoc;
        let inFlight = false;
        const conflict409 = new AxiosError('Conflict', 'ERR_BAD_REQUEST', undefined, undefined, {
            status: 409,
            statusText: 'Conflict',
            headers: {},
            config: {} as never,
            data: { message: '检测到文件已被修改，请先加载最新内容' },
        });
        vi.mocked(offlineApi.createOfflineDocumentDebugExecution)
            .mockImplementationOnce(async () => {
                inFlight = true;
                throw conflict409;
            })
            .mockResolvedValueOnce({
                executionId: 'exec-retried',
                status: 'CREATED',
            } as Awaited<ReturnType<typeof offlineApi.createOfflineDocumentDebugExecution>>);
        vi.mocked(offlineApi.listOfflineExecutions).mockResolvedValue([]);

        const waitForInFlightSave = vi.fn(async () => {
            if (inFlight) {
                latestDoc = { ...initialDoc, documentHash: 'hash-v2', documentUpdatedAt: 200 };
                inFlight = false;
            }
        });

        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(initialDoc),
            flowDocument: initialDoc,
            waitForInFlightSave,
            hasInFlightSave: () => inFlight,
            getLatestFlowDocument: () => latestDoc,
        });

        await act(async () => {
            await result.current.execute();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledTimes(2);
        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenNthCalledWith(1, expect.objectContaining({
            documentHash: 'hash-v1',
        }));
        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenNthCalledWith(2, expect.objectContaining({
            documentHash: 'hash-v2',
            documentUpdatedAt: 200,
        }));
    });

    it('does not retry a 409 conflict when no concurrent autosave updated the document version', async () => {
        const offlineApi = await import('../../../api/offline');
        const { AxiosError } = await import('axios');
        const initialDoc = { ...makeDocument(), documentHash: 'hash-v1', documentUpdatedAt: 100 };
        const conflict409 = new AxiosError('Conflict', 'ERR_BAD_REQUEST', undefined, undefined, {
            status: 409,
            statusText: 'Conflict',
            headers: {},
            config: {} as never,
            data: { message: '检测到文件已被修改，请先加载最新内容' },
        });
        vi.mocked(offlineApi.createOfflineDocumentDebugExecution).mockRejectedValue(conflict409);

        const showFeedback = vi.fn();
        const { result } = renderExecutionAndSchedule({
            draftSession: makeSession(initialDoc),
            flowDocument: initialDoc,
            waitForInFlightSave: vi.fn(async () => undefined),
            hasInFlightSave: () => true,
            getLatestFlowDocument: () => initialDoc,
            showFeedback,
        });

        await act(async () => {
            await result.current.execute();
        });

        expect(offlineApi.createOfflineDocumentDebugExecution).toHaveBeenCalledTimes(1);
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({
            tone: 'error',
            title: '调试执行失败',
        }));
    });
});

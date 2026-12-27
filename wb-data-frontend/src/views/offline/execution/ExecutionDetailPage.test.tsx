import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { getOfflineExecution, getOfflineExecutionLogs } from '../../../api/offline';
import { useAuthStore } from '../../../utils/auth';
import ExecutionDetailPage from './ExecutionDetailPage';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineExecution: vi.fn(),
        getOfflineExecutionLogs: vi.fn(),
    };
});

vi.mock('react-virtuoso', () => ({
    Virtuoso: ({ data, itemContent }: {
        data: unknown[];
        itemContent: (index: number, item: unknown) => React.ReactNode;
    }) => (
        <div>{data.map((item, index) => <div key={index}>{itemContent(index, item)}</div>)}</div>
    ),
}));

const getOfflineExecutionMock = vi.mocked(getOfflineExecution);
const getOfflineExecutionLogsMock = vi.mocked(getOfflineExecutionLogs);

function renderPage(initialEntry: string) {
    return render(
        <MemoryRouter initialEntries={[initialEntry]}>
            <Routes>
                <Route path="/offline/executions/:executionId" element={<ExecutionDetailPage />} />
                <Route path="/offline" element={<div>offline workbench</div>} />
            </Routes>
        </MemoryRouter>,
    );
}

describe('ExecutionDetailPage', () => {
    beforeEach(() => {
        useAuthStore.setState({
            token: 'token',
            userInfo: { id: 1, username: 'alice', displayName: 'Alice', systemRole: 'USER' },
            systemAdmin: false,
            currentGroup: { id: 4, name: 'policy', description: '', role: 'DEVELOPER' },
            accessibleGroups: [{ id: 4, name: 'policy', description: '', role: 'DEVELOPER' }],
            permissions: ['offline.read'],
            contextLoaded: true,
        });
    });

    afterEach(() => {
        cleanup();
        vi.clearAllMocks();
    });

    it('fetches all logs even when execution has zero business nodes', async () => {
        getOfflineExecutionMock.mockResolvedValue({
            executionId: 'exec-empty',
            mode: 'DEBUG',
            flowPath: '_flows/policy/demo/flow.yaml',
            requestedBy: 1,
            branch: 'main',
            sourceRevision: 'rev1',
            status: 'FAILED',
            createdAt: '2026-09-13T04:48:06Z',
            startDate: '2026-09-13T04:48:06Z',
            endDate: '2026-09-13T04:48:07Z',
            taskRuns: [
                {
                    taskId: 'flow_dag',
                    status: 'FAILED',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:07Z',
                },
                {
                    taskId: 'parallel_1',
                    status: 'FAILED',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:07Z',
                },
            ],
            parameterResolutionStatus: 'NONE',
            parameters: [],
        });
        getOfflineExecutionLogsMock.mockResolvedValue([
            { timestamp: '2026-09-13T04:48:06Z', taskId: null, level: 'ERROR', message: 'orchestrator failure' },
        ]);

        renderPage('/offline/executions/exec-empty');

        await waitFor(() => expect(screen.getByText('orchestrator failure')).toBeTruthy());
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledWith(4, 'exec-empty', undefined);
        expect(screen.getByRole('button', { name: '全部日志' }).getAttribute('aria-pressed')).toBe('true');
        expect(screen.queryByRole('button', { name: 'flow_dag' })).toBeNull();
        expect(screen.queryByRole('button', { name: 'parallel_1' })).toBeNull();
        expect(document.querySelector('.log-viewer--no-task')).toBeNull();
        expect(screen.getByText('编排层')).toBeTruthy();
    });

    it('loads specific node from query param and switches to all logs tab', async () => {
        getOfflineExecutionMock.mockResolvedValue({
            executionId: 'exec-1',
            mode: 'DEBUG',
            flowPath: '_flows/policy/demo/flow.yaml',
            requestedBy: 1,
            branch: 'main',
            sourceRevision: 'rev1',
            status: 'SUCCESS',
            createdAt: '2026-09-13T04:48:06Z',
            startDate: '2026-09-13T04:48:06Z',
            endDate: '2026-09-13T04:48:08Z',
            taskRuns: [
                {
                    taskId: 'sql_node_1',
                    status: 'SUCCESS',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:08Z',
                },
            ],
            parameterResolutionStatus: 'NONE',
            parameters: [],
        });
        getOfflineExecutionLogsMock
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: 'sql_node_1', level: 'INFO', message: 'node log line' },
            ])
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: null, level: 'INFO', message: 'all log line' },
            ]);

        renderPage('/offline/executions/exec-1?taskId=sql_node_1');

        await waitFor(() => expect(screen.getByText('node log line')).toBeTruthy());
        expect(getOfflineExecutionLogsMock).toHaveBeenCalledWith(4, 'exec-1', 'sql_node_1');
        expect(document.querySelector('.log-viewer--no-task')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '全部日志' }));
        await waitFor(() => expect(screen.getByText('all log line')).toBeTruthy());
        expect(getOfflineExecutionLogsMock).toHaveBeenLastCalledWith(4, 'exec-1', undefined);
        expect(document.querySelector('.log-viewer--no-task')).toBeNull();
    });

    it('offers all-logs shortcut when a selected node has no logs', async () => {
        getOfflineExecutionMock.mockResolvedValue({
            executionId: 'exec-1',
            mode: 'DEBUG',
            flowPath: '_flows/policy/demo/flow.yaml',
            requestedBy: 1,
            branch: 'main',
            sourceRevision: 'rev1',
            status: 'FAILED',
            createdAt: '2026-09-13T04:48:06Z',
            startDate: '2026-09-13T04:48:06Z',
            endDate: '2026-09-13T04:48:08Z',
            taskRuns: [
                {
                    taskId: 'sql_node_1',
                    status: 'FAILED',
                    startDate: '2026-09-13T04:48:06Z',
                    endDate: '2026-09-13T04:48:08Z',
                },
            ],
            parameterResolutionStatus: 'NONE',
            parameters: [],
        });
        getOfflineExecutionLogsMock
            .mockResolvedValueOnce([])
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: null, level: 'ERROR', message: 'fallback error' },
            ]);

        renderPage('/offline/executions/exec-1?taskId=sql_node_1');

        await waitFor(() => expect(screen.getByText('当前节点暂无日志')).toBeTruthy());
        fireEvent.click(screen.getByRole('button', { name: '查看全部日志' }));
        await waitFor(() => expect(screen.getByText('fallback error')).toBeTruthy());
        expect(getOfflineExecutionLogsMock).toHaveBeenLastCalledWith(4, 'exec-1', undefined);
    });

    it('supports inline retry for detail error and log error', async () => {
        getOfflineExecutionMock
            .mockRejectedValueOnce(new Error('详情读取失败'))
            .mockResolvedValueOnce({
                executionId: 'exec-retry',
                mode: 'DEBUG',
                flowPath: '_flows/policy/demo/flow.yaml',
                requestedBy: 1,
                branch: 'main',
                sourceRevision: 'rev1',
                status: 'SUCCESS',
                createdAt: '2026-09-13T04:48:06Z',
                startDate: '2026-09-13T04:48:06Z',
                endDate: '2026-09-13T04:48:08Z',
                taskRuns: [],
                parameterResolutionStatus: 'NONE',
                parameters: [],
            });
        getOfflineExecutionLogsMock
            .mockRejectedValueOnce(new Error('日志读取失败'))
            .mockResolvedValueOnce([
                { timestamp: '2026-09-13T04:48:06Z', taskId: null, level: 'INFO', message: 'retry ok' },
            ]);

        renderPage('/offline/executions/exec-retry');

        await waitFor(() => expect(screen.getByText('详情读取失败')).toBeTruthy());
        fireEvent.click(screen.getByRole('button', { name: '重试' }));

        await waitFor(() => expect(screen.getByText('日志读取失败')).toBeTruthy());
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        await waitFor(() => expect(screen.getByText('retry ok')).toBeTruthy());
    });
});

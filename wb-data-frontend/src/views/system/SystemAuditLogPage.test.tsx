import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import SystemAuditLogPage from './SystemAuditLogPage';
import { exportSecurityAuditLogsCsv, getSecurityAuditLogs } from '../../api/auditLog';

vi.mock('../../api/auditLog', () => ({
    getSecurityAuditLogs: vi.fn(),
    exportSecurityAuditLogsCsv: vi.fn(),
}));

vi.mock('../../hooks/useOperationFeedback', () => ({
    useOperationFeedback: () => ({
        showFeedback: vi.fn(),
        showError: vi.fn(),
    }),
}));

function renderPage() {
    const queryClient = new QueryClient({
        defaultOptions: {
            queries: { retry: false },
        },
    });
    return render(
        <QueryClientProvider client={queryClient}>
            <SystemAuditLogPage />
        </QueryClientProvider>,
    );
}

describe('SystemAuditLogPage', () => {
    beforeEach(() => {
        vi.mocked(getSecurityAuditLogs).mockReset();
    });

    afterEach(() => {
        cleanup();
    });

    it('renders audit log records and opens full detail dialog with traceId', async () => {
        vi.mocked(getSecurityAuditLogs).mockResolvedValueOnce({
            records: [
                {
                    id: 101,
                    event: 'USER_CHANGE_PASSWORD',
                    actorUserId: 7,
                    actorUsername: 'alice',
                    actorDisplayName: 'Alice Chen',
                    target: 'alice',
                    result: 'SUCCESS',
                    detail: 'ip=10.0.0.8',
                    traceId: 'req-trace-999',
                    createdAt: '2026-12-29T10:15:30',
                },
                {
                    id: 100,
                    event: 'LOGIN_FAILED',
                    actorUserId: null,
                    actorUsername: null,
                    actorDisplayName: null,
                    target: 'ghost',
                    result: 'FAILED',
                    detail: 'ip=10.0.0.9',
                    traceId: null,
                    createdAt: '2026-12-29T10:10:00',
                },
            ],
            total: 2,
            size: 30,
            current: 1,
            pages: 1,
        });

        renderPage();

        expect(await screen.findByText('用户自助修改密码')).toBeTruthy();
        expect(screen.getByText('Alice Chen')).toBeTruthy();
        expect(screen.getByText('匿名 / 系统')).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '查看审计记录 #101' }));

        expect(await screen.findByText('安全审计详情')).toBeTruthy();
        expect(screen.getByText('req-trace-999')).toBeTruthy();
    });

    it('refetches with debounced keyword filter', async () => {
        vi.mocked(getSecurityAuditLogs).mockResolvedValue({
            records: [],
            total: 0,
            size: 30,
            current: 1,
            pages: 0,
        });

        renderPage();
        await waitFor(() => expect(getSecurityAuditLogs).toHaveBeenCalledTimes(1));

        fireEvent.change(screen.getByLabelText('搜索审计日志'), { target: { value: 'datasource:5' } });

        await waitFor(() => expect(getSecurityAuditLogs).toHaveBeenLastCalledWith(
            expect.objectContaining({ keyword: 'datasource:5', page: 1 }),
        ));

        fireEvent.change(screen.getByLabelText('筛选操作人'), { target: { value: 'alice' } });
        fireEvent.change(screen.getByLabelText('开始时间'), { target: { value: '2026-12-29T00:00' } });
        fireEvent.change(screen.getByLabelText('结束时间'), { target: { value: '2026-12-29T23:59' } });

        await waitFor(() => expect(getSecurityAuditLogs).toHaveBeenLastCalledWith(
            expect.objectContaining({
                actorKeyword: 'alice',
                keyword: 'datasource:5',
                startTime: '2026-12-29T00:00',
                endTime: '2026-12-29T23:59',
                page: 1,
            }),
        ));

        const origCreate = URL.createObjectURL;
        const origRevoke = URL.revokeObjectURL;
        URL.createObjectURL = vi.fn(() => 'blob:mock-csv');
        URL.revokeObjectURL = vi.fn();
        try {
            vi.mocked(exportSecurityAuditLogsCsv).mockResolvedValueOnce(new Blob(['ID\n1\n'], { type: 'text/csv' }));

            fireEvent.click(screen.getByRole('button', { name: '导出 CSV' }));

            await waitFor(() => expect(exportSecurityAuditLogsCsv).toHaveBeenCalledWith(
                expect.objectContaining({
                    actorKeyword: 'alice',
                    keyword: 'datasource:5',
                    startTime: '2026-12-29T00:00',
                    endTime: '2026-12-29T23:59',
                }),
            ));
        } finally {
            URL.createObjectURL = origCreate;
            URL.revokeObjectURL = origRevoke;
        }
    });

    it('exports with live actor/keyword input even when clicked before debounce completes', async () => {
        vi.mocked(getSecurityAuditLogs).mockResolvedValue({
            records: [],
            total: 0,
            size: 30,
            current: 1,
            pages: 0,
        });

        renderPage();
        await waitFor(() => expect(getSecurityAuditLogs).toHaveBeenCalledTimes(1));

        const origCreate = URL.createObjectURL;
        const origRevoke = URL.revokeObjectURL;
        URL.createObjectURL = vi.fn(() => 'blob:mock-live-csv');
        URL.revokeObjectURL = vi.fn();
        try {
            vi.mocked(exportSecurityAuditLogsCsv).mockResolvedValueOnce(new Blob(['ID\n'], { type: 'text/csv' }));
            fireEvent.change(screen.getByLabelText('筛选操作人'), { target: { value: '  bob  ' } });
            fireEvent.change(screen.getByLabelText('搜索审计日志'), { target: { value: '  env:uat  ' } });
            fireEvent.click(screen.getByRole('button', { name: '导出 CSV' }));

            await waitFor(() => expect(exportSecurityAuditLogsCsv).toHaveBeenCalledWith(
                expect.objectContaining({
                    actorKeyword: 'bob',
                    keyword: 'env:uat',
                }),
            ));
        } finally {
            URL.createObjectURL = origCreate;
            URL.revokeObjectURL = origRevoke;
        }
    });
});

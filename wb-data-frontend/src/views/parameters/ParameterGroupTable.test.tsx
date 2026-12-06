import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ComponentProps } from 'react';
import type { ParameterGroupSummary } from '../../api/parameterGroups';
import { TooltipProvider } from '../../components/ui/tooltip';
import { formatTimestamp } from '../../utils/pagination';
import { ParameterGroupTable } from '../../components/parameters/ParameterGroupTable';

afterEach(cleanup);

const record: ParameterGroupSummary = {
    id: 12,
    code: 'daily_common',
    name: '日常公共参数',
    description: '日批任务共用日期与租户参数',
    version: 3,
    revision: 8,
    status: 'ACTIVE',
    parameterCount: 2,
    ownerUserId: 1,
    ownerName: 'Alice',
    ownerUsername: 'alice',
    ownerStatus: 'ACTIVE',
    createdBy: 1,
    updatedBy: 1,
    createdAt: '2026-08-14T08:00:00Z',
    updatedAt: '2026-08-15T08:30:00Z',
};

function renderTable(overrides: Partial<ComponentProps<typeof ParameterGroupTable>> = {}) {
    const props: ComponentProps<typeof ParameterGroupTable> = {
        data: [record],
        canWrite: true,
        currentUserId: 1,
        isLoading: false,
        isRefreshing: false,
        errorMessage: '',
        hasActiveFilter: false,
        hasFooter: true,
        onPreview: vi.fn(),
        onEdit: vi.fn(),
        onAction: vi.fn(),
        onCreate: vi.fn(),
        onClearFilters: vi.fn(),
        onRetry: vi.fn(),
        ...overrides,
    };
    const view = render(<TooltipProvider><ParameterGroupTable {...props} /></TooltipProvider>);
    return { props, ...view };
}

describe('ParameterGroupTable', () => {
    it('keeps preview and edit direct and moves archive into the overflow menu', () => {
        const { props } = renderTable();

        const formattedUpdatedAt = formatTimestamp(record.updatedAt);
        expect(formattedUpdatedAt).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
        expect(screen.getByText(formattedUpdatedAt)).toBeTruthy();

        fireEvent.click(screen.getByRole('button', { name: '预览日常公共参数' }));
        expect(props.onPreview).toHaveBeenCalledWith(record);
        fireEvent.click(screen.getByRole('button', { name: '编辑日常公共参数' }));
        expect(props.onEdit).toHaveBeenCalledWith(record);
        expect(screen.queryByRole('button', { name: '归档日常公共参数' })).toBeNull();

        fireEvent.click(screen.getByRole('button', { name: '日常公共参数的更多操作' }));
        fireEvent.click(screen.getByRole('menuitem', { name: '归档日常公共参数' }));
        expect(props.onAction).toHaveBeenCalledWith(record);
    });

    it('moves restore into the overflow menu for archived groups', () => {
        const archived = { ...record, status: 'ARCHIVED' as const };
        const { props } = renderTable({ data: [archived] });

        expect(screen.queryByRole('button', { name: '编辑日常公共参数' })).toBeNull();
        fireEvent.click(screen.getByRole('button', { name: '日常公共参数的更多操作' }));
        fireEvent.click(screen.getByRole('menuitem', { name: '恢复日常公共参数' }));
        expect(props.onAction).toHaveBeenCalledWith(archived);
    });

    it('exposes only preview to read-only users', () => {
        renderTable({ canWrite: false });

        expect(screen.getByRole('button', { name: '预览日常公共参数' })).toBeTruthy();
        expect(screen.queryByRole('button', { name: '编辑日常公共参数' })).toBeNull();
        expect(screen.queryByRole('button', { name: '日常公共参数的更多操作' })).toBeNull();
    });

    it('shows the filtered empty state and clears search and status filters', () => {
        const { props } = renderTable({ data: [], hasActiveFilter: true, hasFooter: false });

        expect(screen.getByText('没有匹配的参数组')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '清空筛选' }));
        expect(props.onClearFilters).toHaveBeenCalledOnce();
    });

    it('renders loading and initial error states', () => {
        const loading = renderTable({ data: [], isLoading: true, hasFooter: false });
        expect(loading.container.querySelector('.wb-list-skeleton')).toBeTruthy();
        loading.unmount();

        const { props } = renderTable({ data: [], errorMessage: '网络连接失败', hasFooter: false });
        fireEvent.click(screen.getByRole('button', { name: '重试' }));
        expect(props.onRetry).toHaveBeenCalledOnce();
    });

    it('restricts selection and owner transfer for non-admin users to their own parameter groups', () => {
        const ownGroup = record;
        const otherGroup: ParameterGroupSummary = {
            ...record,
            id: 19,
            name: '他人的参数组',
            ownerUserId: 2,
            ownerName: 'Bob',
            ownerUsername: 'bob',
            ownerStatus: 'DISABLED',
        };
        const { props } = renderTable({
            data: [ownGroup, otherGroup],
            currentUserId: 1,
            canManageOthersOwnership: false,
            selectedIds: [],
            onToggleRow: vi.fn(),
            onToggleAll: vi.fn(),
            onTransferOwner: vi.fn(),
        });

        expect(screen.getByText('已停用')).toBeTruthy();
        const checkboxes = screen.getAllByRole('checkbox') as HTMLInputElement[];
        expect(checkboxes[1].disabled).toBe(false);
        expect(checkboxes[2].disabled).toBe(true);

        fireEvent.click(screen.getByRole('button', { name: '日常公共参数的更多操作' }));
        fireEvent.click(screen.getByRole('menuitem', { name: '转移负责人' }));
        expect(props.onTransferOwner).toHaveBeenCalledWith(ownGroup);

        expect(screen.queryByRole('button', { name: '编辑他人的参数组' })).toBeNull();
        expect(screen.queryByRole('button', { name: '他人的参数组的更多操作' })).toBeNull();
    });

    it('exposes sharing action when onManageSharing is provided and renders shared tab read-only', () => {
        const onManageSharing = vi.fn();
        renderTable({
            onManageSharing,
            data: [{ ...record, visibility: 'SHARED_GROUPS', sharedGroupCount: 2 }],
        });

        expect(screen.getByText('共享 2 组')).toBeTruthy();
        fireEvent.click(screen.getByRole('button', { name: '日常公共参数的更多操作' }));
        fireEvent.click(screen.getByRole('menuitem', { name: '共享设置' }));
        expect(onManageSharing).toHaveBeenCalled();

        cleanup();
        renderTable({
            mode: 'shared',
            canWrite: false,
            data: [{ ...record, scope: 'GROUP', sourceGroupId: 9, sourceGroupName: '数仓核心组' }],
        });

        expect(screen.getByText('数仓核心组')).toBeTruthy();
        expect(screen.getByRole('button', { name: '预览日常公共参数' })).toBeTruthy();
        expect(screen.queryByRole('button', { name: '编辑日常公共参数' })).toBeNull();
        expect(screen.queryByRole('button', { name: '日常公共参数的更多操作' })).toBeNull();
    });
});

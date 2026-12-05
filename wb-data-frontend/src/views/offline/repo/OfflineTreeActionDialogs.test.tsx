import { useState, type ComponentProps } from 'react';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { OfflineCrossGroupDependency, OfflineRepoTreeResponse } from '../../../api/offline';
import { OfflineTreeActionDialogs } from './OfflineTreeActionDialogs';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineRepoTreeChildren: vi.fn().mockResolvedValue({ childrenByParent: {} }),
        searchOfflineRepoTree: vi.fn().mockResolvedValue({ root: null }),
    };
});

vi.mock('./OfflineRepoTree', async () => import('./offlineRepoTreeDouble.test-helper'));

vi.mock('../../../components/owner/OwnerSelect', () => ({
    OwnerSelect: ({
        id,
        ariaLabel,
        className,
        value,
        disabled,
        onChange,
    }: {
        id?: string;
        ariaLabel?: string;
        className?: string;
        value?: number | null;
        disabled?: boolean;
        onChange: (userId: number | null) => void;
    }) => (
        <select
            id={id}
            aria-label={ariaLabel}
            className={className}
            value={value ?? ''}
            disabled={disabled}
            onChange={(event) => onChange(event.target.value ? Number(event.target.value) : null)}
        >
            <option value="1">系统管理员 (@sys_admin)</option>
            <option value="2">张三 (@zhangsan)</option>
        </select>
    ),
}));

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

const repoTree: OfflineRepoTreeResponse = {
    groupId: 1,
    root: {
        id: '_flows',
        name: 'policy',
        path: '_flows',
        kind: 'ROOT',
        scheduleState: 'NONE',
        schedulePeriod: null,
        dependencyCount: 0,
        children: [
            {
                id: 'dir-1',
                name: '政策配置',
                path: '_flows/政策配置',
                kind: 'DIRECTORY',
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
                children: [],
            },
            {
                id: 'dir-2',
                name: '数据接入',
                path: '_flows/数据接入',
                kind: 'DIRECTORY',
                scheduleState: 'NONE',
                schedulePeriod: null,
                dependencyCount: 0,
                children: [],
            },
        ],
    },
    recentFlowPaths: [],
};

const noop = () => undefined;

function buildDialogProps(overrides?: Partial<ComponentProps<typeof OfflineTreeActionDialogs>['createFlow']>) {
    return {
        repoTree,
        canWrite: true,
        createFlow: {
            open: true,
            name: '',
            parentPath: '',
            groupId: 1,
            ownerUserId: 1,
            onOwnerUserIdChange: vi.fn(),
            timezone: 'Asia/Shanghai',
            crossGroupDependency: 'ALLOW' as OfflineCrossGroupDependency,
            onCrossGroupDependencyChange: vi.fn(),
            pending: false,
            error: '',
            onOpenChange: vi.fn(),
            onNameChange: vi.fn(),
            onParentPathChange: vi.fn(),
            onTimezoneChange: vi.fn(),
            onSubmit: vi.fn(),
            ...overrides,
        },
        createFolder: {
            open: false,
            name: '',
            parentPath: '',
            pending: false,
            onOpenChange: noop,
            onNameChange: noop,
            onParentPathChange: noop,
            onSubmit: noop,
        },
        deleteFlow: {
            open: false,
            name: '',
            groupId: 1,
            path: '',
            pending: false,
            onOpenChange: noop,
            onSubmit: noop,
        },
        deleteFolder: {
            open: false,
            name: '',
            pending: false,
            onOpenChange: noop,
            onSubmit: noop,
        },
        renameFlow: {
            open: false,
            name: '',
            originalName: '',
            pending: false,
            onOpenChange: noop,
            onNameChange: noop,
            onSubmit: noop,
        },
        renameFolder: {
            open: false,
            name: '',
            originalName: '',
            pending: false,
            onOpenChange: noop,
            onNameChange: noop,
            onSubmit: noop,
        },
        contextMenu: {
            open: false,
            position: null,
            node: null,
            onOpenChange: noop,
            onCopyFlowName: noop,
            onOpenNewFlow: noop,
            onOpenNewFolder: noop,
            onOpenRenameFlow: noop,
            onOpenRenameFolder: noop,
            onOpenDeleteFlow: noop,
            onOpenDeleteFolder: noop,
        },
    } satisfies ComponentProps<typeof OfflineTreeActionDialogs>;
}

describe('OfflineTreeActionDialogs', () => {
    it('submits on Enter when task name is non-empty and disables submit when empty', () => {
        const onSubmit = vi.fn();
        const { rerender } = render(<OfflineTreeActionDialogs {...buildDialogProps({ onSubmit })} />);

        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const submitBtn = within(dialog).getByRole('button', { name: '创建' }) as HTMLButtonElement;
        expect(submitBtn.disabled).toBe(true);

        const form = submitBtn.closest('form')!;
        fireEvent.submit(form);
        expect(onSubmit).not.toHaveBeenCalled();

        rerender(<OfflineTreeActionDialogs {...buildDialogProps({ name: 'dwd_policy_all_d', parentPath: '政策配置', onSubmit })} />);
        const enabledSubmitBtn = within(dialog).getByRole('button', { name: '创建' }) as HTMLButtonElement;
        expect(enabledSubmitBtn.disabled).toBe(false);

        expect(within(dialog).getByText('已选：政策配置')).toBeTruthy();
        expect(within(dialog).getByText('policy / 政策配置 / dwd_policy_all_d')).toBeTruthy();

        fireEvent.submit(form);
        expect(onSubmit).toHaveBeenCalledTimes(1);
    });

    it('renders inline error alert and toggles cross-group dependency switch', () => {
        function ControlledSwitchHarness() {
            const [policy, setPolicy] = useState<OfflineCrossGroupDependency>('ALLOW');
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps({
                        name: 'dup_flow',
                        error: '同名任务已存在',
                        crossGroupDependency: policy,
                        onCrossGroupDependencyChange: setPolicy,
                    })}
                />
            );
        }

        render(<ControlledSwitchHarness />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });

        expect(within(dialog).getByRole('alert').textContent).toContain('同名任务已存在');

        const toggle = within(dialog).getByRole('switch', { name: '允许被其他项目组依赖' });
        expect(toggle.getAttribute('aria-checked')).toBe('true');
        fireEvent.click(toggle);
        expect(toggle.getAttribute('aria-checked')).toBe('false');
    });

    it('filters and selects timezone inside dialog container and resets query on close', async () => {
        const onTimezoneChange = vi.fn();
        function ControlledDialog({ open }: { open: boolean }) {
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps({
                        open,
                        timezone: 'Asia/Shanghai',
                        onTimezoneChange,
                    })}
                />
            );
        }

        const { rerender } = render(<ControlledDialog open />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const tzInput = within(dialog).getByRole('combobox', { name: '运行时区' }) as HTMLInputElement;
        expect(tzInput.value).toBe('Asia/Shanghai');

        fireEvent.click(tzInput.parentElement?.querySelector('[data-slot="combobox-trigger"]') as HTMLElement);
        fireEvent.change(tzInput, { target: { value: 'Tokyo' } });
        const tokyoOption = await within(dialog).findByText('Asia/Tokyo');
        expect(dialog.contains(tokyoOption)).toBe(true);

        fireEvent.click(tokyoOption);
        expect(onTimezoneChange).toHaveBeenCalledWith('Asia/Tokyo');

        rerender(<ControlledDialog open={false} />);
        rerender(<ControlledDialog open />);
        const reopenedDialog = screen.getByRole('dialog', { name: '新建任务' });
        const reopenedInput = within(reopenedDialog).getByRole('combobox', { name: '运行时区' }) as HTMLInputElement;
        expect(reopenedInput.value).toBe('Asia/Shanghai');
    });

    it('clears directory search input via clear button', async () => {
        render(<OfflineTreeActionDialogs {...buildDialogProps()} />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const search = within(dialog).getByPlaceholderText('搜索目录...') as HTMLInputElement;

        fireEvent.change(search, { target: { value: 'not_found_dir' } });
        expect(within(dialog).getByRole('status').textContent).toBe('没有匹配的目录');

        const clearBtn = within(dialog).getByRole('button', { name: '清空目录搜索' });
        fireEvent.click(clearBtn);
        expect(search.value).toBe('');
        await waitFor(() => {
            expect(within(dialog).queryByRole('status')).toBeNull();
        });
        expect(within(dialog).getByRole('button', { name: '政策配置' })).toBeTruthy();
    });
});

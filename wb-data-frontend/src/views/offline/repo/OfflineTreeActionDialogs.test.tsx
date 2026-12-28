import { useState, type ComponentProps } from 'react';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { getOfflineRepoTreeChildren } from '../../../api/offline';
import type { OfflineCrossGroupDependency, OfflineRepoTreeNode, OfflineRepoTreeResponse } from '../../../api/offline';
import { OfflineTreeActionDialogs } from './OfflineTreeActionDialogs';
import {
    FLOW_NAME_CONSECUTIVE_DOT_MESSAGE,
    FLOW_NAME_HELPER_TEXT,
    FLOW_NAME_INVALID_MESSAGE,
    FLOW_RENAME_NOTICE_TEXT,
} from './flowNameValidation';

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
    recentFlowNodes: [],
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

    it('shows the task name placeholder and helper text without an error', () => {
        render(<OfflineTreeActionDialogs {...buildDialogProps()} />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });

        expect(within(dialog).getByPlaceholderText('例如：daily_user_stats')).toBeTruthy();
        expect(within(dialog).getByText(FLOW_NAME_HELPER_TEXT)).toBeTruthy();
        expect(within(dialog).queryByRole('alert')).toBeNull();
    });

    it('blocks an invalid task name inline and recovers once the name becomes valid', () => {
        const onSubmit = vi.fn();
        function Harness() {
            const [name, setName] = useState('');
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps({ name, onNameChange: setName, onSubmit })}
                />
            );
        }

        render(<Harness />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        const submitBtn = within(dialog).getByRole('button', { name: '创建' }) as HTMLButtonElement;

        fireEvent.change(input, { target: { value: '用户日汇总统计' } });
        expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
        expect(within(dialog).getByRole('alert').textContent).toContain(FLOW_NAME_INVALID_MESSAGE);
        expect(input.getAttribute('aria-invalid')).toBe('true');
        expect(submitBtn.disabled).toBe(true);

        fireEvent.submit(submitBtn.closest('form')!);
        expect(onSubmit).not.toHaveBeenCalled();

        fireEvent.change(input, { target: { value: 'daily_user_stats' } });
        expect(within(dialog).queryByRole('alert')).toBeNull();
        expect(input.getAttribute('aria-invalid')).toBeNull();
        expect(submitBtn.disabled).toBe(false);

        fireEvent.submit(submitBtn.closest('form')!);
        expect(onSubmit).toHaveBeenCalledTimes(1);
    });

    it('shows a backend create error inline below the task name input', () => {
        render(<OfflineTreeActionDialogs {...buildDialogProps({
            name: 'daily_user_stats',
            error: '任务名称已存在',
        })} />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });

        const alerts = within(dialog).getAllByRole('alert');
        expect(alerts).toHaveLength(1);
        expect(alerts[0].textContent).toContain('任务名称已存在');

        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        expect(input.getAttribute('aria-invalid')).toBe('true');
        expect(input.value).toBe('daily_user_stats');

        const field = input.closest('.offline-create-field')!;
        expect(field.contains(alerts[0])).toBe(true);
        expect(
            field.compareDocumentPosition(alerts[0]) & Node.DOCUMENT_POSITION_FOLLOWING,
        ).toBeTruthy();
    });

    it('keeps the folder create banner and allows Chinese folder names', () => {
        const props = buildDialogProps();
        render(
            <OfflineTreeActionDialogs
                {...props}
                createFlow={{ ...props.createFlow, open: false }}
                createFolder={{ ...props.createFolder, open: true, name: '政策配置', error: '同名文件夹已存在' }}
            />
        );
        const folderDialog = screen.getByRole('dialog', { name: '新建文件夹' });

        const alerts = within(folderDialog).getAllByRole('alert');
        expect(alerts).toHaveLength(1);
        expect(alerts[0].textContent).toContain('同名文件夹已存在');

        const submitBtn = within(folderDialog).getByRole('button', { name: '创建' }) as HTMLButtonElement;
        expect(submitBtn.disabled).toBe(false);
    });

    it('validates the task rename inline and blocks submission until the name is valid', () => {
        const onSubmit = vi.fn();
        function Harness() {
            const [name, setName] = useState('用户日汇总统计');
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps()}
                    createFlow={{ ...buildDialogProps().createFlow, open: false }}
                    renameFlow={{
                        open: true,
                        name,
                        originalName: '用户日汇总统计',
                        pending: false,
                        onOpenChange: noop,
                        onNameChange: setName,
                        onSubmit,
                    }}
                />
            );
        }

        render(<Harness />);
        const dialog = screen.getByRole('dialog', { name: '重命名任务' });
        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        const renameBtn = within(dialog).getByRole('button', { name: '重命名' }) as HTMLButtonElement;

        expect(input.value).toBe('用户日汇总统计');
        expect(within(dialog).getByText(FLOW_RENAME_NOTICE_TEXT)).toBeTruthy();
        expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
        expect(within(dialog).getByRole('alert').textContent).toContain(FLOW_NAME_INVALID_MESSAGE);
        expect(renameBtn.disabled).toBe(true);

        fireEvent.submit(renameBtn.closest('form')!);
        expect(onSubmit).not.toHaveBeenCalled();

        fireEvent.change(input, { target: { value: 'daily_user_stats' } });
        expect(within(dialog).queryByRole('alert')).toBeNull();
        expect(input.getAttribute('aria-invalid')).toBeNull();
        expect(renameBtn.disabled).toBe(false);

        fireEvent.submit(renameBtn.closest('form')!);
        expect(onSubmit).toHaveBeenCalledTimes(1);
    });

    it('shows the rename backend error inline and preserves the current name', () => {
        const props = buildDialogProps();
        render(
            <OfflineTreeActionDialogs
                {...props}
                createFlow={{ ...props.createFlow, open: false }}
                renameFlow={{
                    open: true,
                    name: 'daily_user_stats',
                    originalName: 'daily_user_stats',
                    pending: false,
                    error: '重命名任务失败：目标目录已存在',
                    onOpenChange: noop,
                    onNameChange: noop,
                    onSubmit: noop,
                }}
            />
        );
        const dialog = screen.getByRole('dialog', { name: '重命名任务' });

        const alerts = within(dialog).getAllByRole('alert');
        expect(alerts).toHaveLength(1);
        expect(alerts[0].textContent).toContain('重命名任务失败：目标目录已存在');

        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        expect(input.value).toBe('daily_user_stats');
        expect(input.getAttribute('aria-invalid')).toBe('true');
    });

    it('does not apply task rename rules to folders', () => {
        const props = buildDialogProps();
        render(
            <OfflineTreeActionDialogs
                {...props}
                createFlow={{ ...props.createFlow, open: false }}
                renameFolder={{
                    open: true,
                    name: '政策配置',
                    originalName: '政策配置',
                    pending: false,
                    onOpenChange: noop,
                    onNameChange: noop,
                    onSubmit: noop,
                }}
            />
        );
        const dialog = screen.getByRole('dialog', { name: '重命名文件夹' });

        expect(within(dialog).queryByText(FLOW_RENAME_NOTICE_TEXT)).toBeNull();
        const renameBtn = within(dialog).getByRole('button', { name: '重命名' }) as HTMLButtonElement;
        expect(renameBtn.disabled).toBe(false);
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

    it('新建任务时首尾空格立即内联报错并禁用提交按钮', () => {
        const onSubmit = vi.fn();
        function Harness() {
            const [name, setName] = useState('');
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps({ name, onNameChange: setName, onSubmit })}
                />
            );
        }

        render(<Harness />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        const submitBtn = within(dialog).getByRole('button', { name: '创建' }) as HTMLButtonElement;

        expect(within(dialog).queryByRole('alert')).toBeNull();
        expect(submitBtn.disabled).toBe(true);

        fireEvent.change(input, { target: { value: ' abc ' } });
        expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
        expect(within(dialog).getByRole('alert').textContent).toBe(FLOW_NAME_INVALID_MESSAGE);
        expect(input.getAttribute('aria-invalid')).toBe('true');
        expect(submitBtn.disabled).toBe(true);

        fireEvent.submit(submitBtn.closest('form')!);
        expect(onSubmit).not.toHaveBeenCalled();
    });

    it('新建任务时名称包含连续的点立即内联报错并禁用提交按钮', () => {
        const onSubmit = vi.fn();
        function Harness() {
            const [name, setName] = useState('');
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps({ name, onNameChange: setName, onSubmit })}
                />
            );
        }

        render(<Harness />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        const submitBtn = within(dialog).getByRole('button', { name: '创建' }) as HTMLButtonElement;

        fireEvent.change(input, { target: { value: 'a..b' } });
        expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
        expect(within(dialog).getByRole('alert').textContent).toBe(FLOW_NAME_CONSECUTIVE_DOT_MESSAGE);
        expect(submitBtn.disabled).toBe(true);

        fireEvent.submit(submitBtn.closest('form')!);
        expect(onSubmit).not.toHaveBeenCalled();

        fireEvent.change(input, { target: { value: 'a.b' } });
        expect(within(dialog).queryByRole('alert')).toBeNull();
        expect(submitBtn.disabled).toBe(false);

        fireEvent.submit(submitBtn.closest('form')!);
        expect(onSubmit).toHaveBeenCalledTimes(1);
    });

    it('新建任务时纯空格名称立即内联报错并禁用提交按钮', () => {
        const onSubmit = vi.fn();
        function Harness() {
            const [name, setName] = useState('');
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps({ name, onNameChange: setName, onSubmit })}
                />
            );
        }

        render(<Harness />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        const submitBtn = within(dialog).getByRole('button', { name: '创建' }) as HTMLButtonElement;

        fireEvent.change(input, { target: { value: ' ' } });
        expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
        expect(within(dialog).getByRole('alert').textContent).toBe(FLOW_NAME_INVALID_MESSAGE);
        expect(submitBtn.disabled).toBe(true);

        fireEvent.submit(submitBtn.closest('form')!);
        expect(onSubmit).not.toHaveBeenCalled();
    });

    it('重命名任务时非法名称内联报错且提交与回车均被拦截', () => {
        const onSubmit = vi.fn();
        function Harness() {
            const [name, setName] = useState('abc ');
            return (
                <OfflineTreeActionDialogs
                    {...buildDialogProps()}
                    createFlow={{ ...buildDialogProps().createFlow, open: false }}
                    renameFlow={{
                        open: true,
                        name,
                        originalName: 'daily_user_stats',
                        pending: false,
                        onOpenChange: noop,
                        onNameChange: setName,
                        onSubmit,
                    }}
                />
            );
        }

        render(<Harness />);
        const dialog = screen.getByRole('dialog', { name: '重命名任务' });
        const input = within(dialog).getByRole('textbox', { name: '任务名称' }) as HTMLInputElement;
        const renameBtn = within(dialog).getByRole('button', { name: '重命名' }) as HTMLButtonElement;

        expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
        expect(within(dialog).getByRole('alert').textContent).toBe(FLOW_NAME_INVALID_MESSAGE);
        expect(renameBtn.disabled).toBe(true);

        fireEvent.submit(renameBtn.closest('form')!);
        expect(onSubmit).not.toHaveBeenCalled();
        fireEvent.keyDown(input, { key: 'Enter' });
        expect(onSubmit).not.toHaveBeenCalled();

        fireEvent.change(input, { target: { value: 'a..b' } });
        expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
        expect(within(dialog).getByRole('alert').textContent).toBe(FLOW_NAME_CONSECUTIVE_DOT_MESSAGE);
        expect(renameBtn.disabled).toBe(true);

        fireEvent.submit(renameBtn.closest('form')!);
        expect(onSubmit).not.toHaveBeenCalled();
        fireEvent.keyDown(input, { key: 'Enter' });
        expect(onSubmit).not.toHaveBeenCalled();
    });

    it('重命名进行中时隐藏关闭按钮并禁止 Esc 关闭弹窗', () => {
        const onOpenChange = vi.fn();
        const props = buildDialogProps();
        render(
            <OfflineTreeActionDialogs
                {...props}
                createFlow={{ ...props.createFlow, open: false }}
                renameFlow={{
                    open: true,
                    name: 'daily_user_stats',
                    originalName: 'daily_user_stats',
                    pending: true,
                    onOpenChange,
                    onNameChange: noop,
                    onSubmit: noop,
                }}
            />
        );

        const dialog = screen.getByRole('dialog', { name: '重命名任务' });
        expect(within(dialog).queryByRole('button', { name: '关闭' })).toBeNull();
        expect((within(dialog).getByRole('button', { name: '取消' }) as HTMLButtonElement).disabled).toBe(true);
        expect((within(dialog).getByRole('button', { name: '重命名中…' }) as HTMLButtonElement).disabled).toBe(true);

        fireEvent.keyDown(document, { key: 'Escape' });
        expect(onOpenChange).not.toHaveBeenCalled();
        expect(screen.getByRole('dialog', { name: '重命名任务' })).toBeTruthy();
    });

    it('新建任务预览路径保留同名前缀的相对目录', () => {
        render(<OfflineTreeActionDialogs {...buildDialogProps({ parentPath: '_flows_backup/T', name: 't1' })} />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const code = dialog.querySelector('.offline-create-path-preview code') as HTMLElement;

        expect(code.textContent).toContain('_flows_backup/T');
        expect(code.textContent).not.toContain('policy / _backup');
    });

    it('新建任务预览按相对父目录直接展示目录段', () => {
        render(<OfflineTreeActionDialogs {...buildDialogProps({ parentPath: '模拟验收', name: 't1' })} />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const code = dialog.querySelector('.offline-create-path-preview code') as HTMLElement;

        expect(code.textContent).toBe('policy / 模拟验收 / t1');
    });

    it('P2⑦ 预览内部已是相对 _flows/T（真实子文件夹 _flows）时绝不二次剥成 T', () => {
        render(<OfflineTreeActionDialogs {...buildDialogProps({ parentPath: '_flows/T', name: 'job' })} />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const code = dialog.querySelector('.offline-create-path-preview code') as HTMLElement;
        expect(code.textContent).toBe('policy / _flows/T / job');
    });

    it('P2⑦ 预览根目录空串直接生成 policy / 名称', () => {
        render(<OfflineTreeActionDialogs {...buildDialogProps({ parentPath: '', name: 'root_job' })} />);
        const dialog = screen.getByRole('dialog', { name: '新建任务' });
        const code = dialog.querySelector('.offline-create-path-preview code') as HTMLElement;
        expect(code.textContent).toBe('policy / root_job');
    });

    it('P2⑦ PathPicker 回显 revealPath 用完整 API 路径且点击目录回传相对路径（含子文件夹 _flows）', async () => {
        const makeDir = (path: string, name: string, children: OfflineRepoTreeNode[] = []): OfflineRepoTreeNode => ({
            id: path,
            name,
            path,
            kind: 'DIRECTORY',
            scheduleState: 'NONE',
            schedulePeriod: null,
            dependencyCount: 0,
            hasChildren: children.length > 0,
            children,
        });
        const treeWithInnerFlows: OfflineRepoTreeResponse = {
            ...repoTree,
            root: {
                ...repoTree.root,
                children: [
                    makeDir('_flows/_flows', '_flows', [makeDir('_flows/_flows/T', 'T')]),
                    makeDir('_flows/_flows_backup', '_flows_backup', [makeDir('_flows/_flows_backup/T', 'T')]),
                ],
            },
        };
        const onParentPathChange = vi.fn();
        const props = buildDialogProps({ parentPath: '_flows_backup/T', name: 'job', onParentPathChange });
        render(<OfflineTreeActionDialogs {...props} repoTree={treeWithInnerFlows} />);

        await waitFor(() => expect(vi.mocked(getOfflineRepoTreeChildren)).toHaveBeenCalled());
        const rawArg: unknown = vi.mocked(getOfflineRepoTreeChildren).mock.calls[0]?.[1];
        const revealValue = rawArg && typeof rawArg === 'object' && 'revealPath' in rawArg ? rawArg.revealPath : undefined;
        expect(revealValue).toBe('_flows/_flows_backup/T');

        // 点击真实树里名为 T 的第一个目录按钮（属于 _flows/_flows/T 分支）：回传相对 _flows/T
        const buttons = screen.getAllByRole('button', { name: 'T' });
        fireEvent.click(buttons[0]);
        expect(onParentPathChange).toHaveBeenCalledWith('_flows/T');
    });

    it('P2⑦ PathPicker 相对 _flows/T 入站时 revealPath 拼成 _flows/_flows/T 而不是剥成 _flows/T', async () => {
        vi.mocked(getOfflineRepoTreeChildren).mockClear();
        render(<OfflineTreeActionDialogs {...buildDialogProps({ parentPath: '_flows/T', name: 'job' })} />);
        await waitFor(() => expect(vi.mocked(getOfflineRepoTreeChildren)).toHaveBeenCalled());
        const rawArg: unknown = vi.mocked(getOfflineRepoTreeChildren).mock.calls[0]?.[1];
        const revealValue = rawArg && typeof rawArg === 'object' && 'revealPath' in rawArg ? rawArg.revealPath : undefined;
        expect(revealValue).toBe('_flows/_flows/T');
    });
});

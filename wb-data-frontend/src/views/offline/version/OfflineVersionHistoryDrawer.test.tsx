import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { getOfflineFlowVersions } from '../../../api/offline';
import { OfflineVersionHistoryDrawer } from './OfflineVersionHistoryDrawer';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return { ...actual, getOfflineFlowVersions: vi.fn() };
});

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

function response(onlineOnly: boolean) {
    return {
        branch: 'main',
        total: 2,
        page: 1,
        size: 50,
        items: [
            ...(onlineOnly ? [] : [{
                revision: 'WORKTREE',
                kind: 'DEVELOPMENT' as const,
                message: null,
                authorName: null,
                committedAt: null,
                dirty: true,
                publications: [],
            }]),
            {
                revision: 'cccccccc9999',
                kind: 'COMMIT' as const,
                message: '第二次提交',
                authorName: '张三',
                committedAt: '2026-11-08T01:00:00Z',
                dirty: false,
                publications: [{
                    publishRecordId: 2,
                    onlineVersion: 2,
                    afterSha: 'cccccccc9999',
                    pushedAt: '2026-11-08T01:01:00Z',
                    status: 'SUCCESS',
                    currentOnline: true,
                }],
            },
            {
                revision: 'aaaaaaaa4444',
                kind: 'COMMIT' as const,
                message: '第一次提交',
                authorName: '李四',
                committedAt: '2026-11-07T01:00:00Z',
                dirty: false,
                publications: [{
                    publishRecordId: 1,
                    onlineVersion: 1,
                    afterSha: 'aaaaaaaa4444',
                    pushedAt: '2026-11-07T01:01:00Z',
                    status: 'SUCCESS',
                    currentOnline: false,
                }],
            },
        ],
    };
}

describe('OfflineVersionHistoryDrawer', () => {
    it('renders development and online versions and filters online only', async () => {
        vi.mocked(getOfflineFlowVersions).mockImplementation((_groupId, _path, options) =>
            Promise.resolve(response(options?.onlineOnly ?? false)));

        render(<OfflineVersionHistoryDrawer groupId={4} path="_flows/example/flow.yaml" open onOpenChange={vi.fn()} onCompare={vi.fn()} />);

        expect(await screen.findByText('开发版本（工作区）')).toBeTruthy();
        expect(screen.getByText('版本历史 · example')).toBeTruthy();
        expect(document.querySelector('.offline-version-history-drawer .dialog-header p')?.className).toContain('sr-only');
        expect(screen.getByText('第二次提交')).toBeTruthy();
        expect(screen.getByText('线上 v2')).toBeTruthy();
        expect(screen.getByText('当前线上')).toBeTruthy();

        fireEvent.click(screen.getByRole('checkbox', { name: '只看线上版本' }));

        await waitFor(() => {
            expect(getOfflineFlowVersions).toHaveBeenLastCalledWith(4, '_flows/example/flow.yaml', {
                onlineOnly: true,
                page: 1,
                size: 50,
            });
        });
        expect(screen.queryByText('开发版本（工作区）')).toBeNull();
    });

    it('renders publication badges as display-only with localized statuses and selects versions via checkboxes', async () => {
        vi.mocked(getOfflineFlowVersions).mockImplementation((_groupId, _path, options) => {
            const base = response(options?.onlineOnly ?? false);
            return Promise.resolve({
                ...base,
                items: base.items.map((item) => {
                    if (item.revision === 'aaaaaaaa4444') {
                        return {
                            ...item,
                            publications: [
                                {
                                    ...item.publications[0],
                                    status: 'UNKNOWN',
                                },
                                {
                                    publishRecordId: 3,
                                    onlineVersion: 3,
                                    afterSha: 'aaaaaaaa4444',
                                    pushedAt: '2026-11-09T01:01:00Z',
                                    status: 'FAILED',
                                    currentOnline: false,
                                },
                            ],
                        };
                    }
                    return item;
                }),
            });
        });

        render(<OfflineVersionHistoryDrawer groupId={4} path="_flows/example/flow.yaml" open onOpenChange={vi.fn()} onCompare={vi.fn()} />);

        const badgeText = await screen.findByText('线上 v2');
        expect(badgeText.closest('button')).toBeNull();

        const unknownTag = screen.getByText('未确认');
        expect(unknownTag.className).toContain('is-muted');
        expect(unknownTag.closest('.offline-publication-badge')?.className).not.toContain('is-failed');

        const failedTag = screen.getByText('同步失败');
        expect(failedTag.className).toContain('is-failed');
        expect(failedTag.closest('.offline-publication-badge')?.className).toContain('is-failed');

        fireEvent.click(badgeText);
        expect(screen.getByText('选择两个版本进行对比')).toBeTruthy();

        const commitTwo = screen.getByRole('checkbox', { name: '选择提交 ccccccc' }) as HTMLInputElement;
        const commitOne = screen.getByRole('checkbox', { name: '选择提交 aaaaaaa' }) as HTMLInputElement;
        fireEvent.click(commitTwo);
        expect(commitTwo.checked).toBe(true);
        expect(screen.getByText('已选 1/2 个版本')).toBeTruthy();

        fireEvent.click(commitOne);
        expect(commitOne.checked).toBe(true);
        expect((screen.getByRole('button', { name: '对比所选' }) as HTMLButtonElement).disabled).toBe(false);

        fireEvent.click(screen.getByRole('button', { name: '清空' }));
        expect(commitTwo.checked).toBe(false);
        expect(commitOne.checked).toBe(false);
        expect(screen.getByText('选择两个版本进行对比')).toBeTruthy();
    });

    it('supports one-click compare with the previous commit', async () => {
        const onCompare = vi.fn();
        vi.mocked(getOfflineFlowVersions).mockImplementation((_groupId, _path, options) =>
            Promise.resolve(response(options?.onlineOnly ?? false)));

        render(<OfflineVersionHistoryDrawer groupId={4} path="_flows/example/flow.yaml" open onOpenChange={vi.fn()} onCompare={onCompare} />);

        const prevButtons = await screen.findAllByRole('button', { name: '与上一版对比' });
        fireEvent.click(prevButtons[0]);

        expect(onCompare).toHaveBeenCalledTimes(1);
        expect(onCompare.mock.calls[0][0].revision).toBe('aaaaaaaa4444');
        expect(onCompare.mock.calls[0][1].revision).toBe('cccccccc9999');
    });

    it('preserves dirty worktree metadata across onlineOnly filtering', async () => {
        const onCompare = vi.fn();
        vi.mocked(getOfflineFlowVersions).mockImplementation((_groupId, _path, options) =>
            Promise.resolve(response(options?.onlineOnly ?? false)));

        render(<OfflineVersionHistoryDrawer groupId={4} path="_flows/example/flow.yaml" open onOpenChange={vi.fn()} onCompare={onCompare} />);

        await screen.findByText('开发版本（工作区）');
        fireEvent.click(screen.getByRole('checkbox', { name: '只看线上版本' }));
        await waitFor(() => {
            expect(screen.queryByText('开发版本（工作区）')).toBeNull();
        });

        fireEvent.click(screen.getByRole('button', { name: '与当前线上对比' }));
        expect(onCompare).toHaveBeenCalledTimes(1);
        expect(onCompare.mock.calls[0][1]).toMatchObject({
            revision: 'WORKTREE',
            message: '工作区有未提交修改',
        });
    });

    it('shows rollback buttons only on COMMIT rows when canWrite is enabled and invokes onRollback', async () => {
        const onRollback = vi.fn();
        vi.mocked(getOfflineFlowVersions).mockImplementation((_groupId, _path, options) =>
            Promise.resolve(response(options?.onlineOnly ?? false)));

        const { rerender } = render(
            <OfflineVersionHistoryDrawer
                groupId={4}
                path="_flows/example/flow.yaml"
                open
                canWrite={false}
                onOpenChange={vi.fn()}
                onCompare={vi.fn()}
                onRollback={onRollback}
            />,
        );

        await screen.findByText('第二次提交');
        expect(screen.queryByRole('button', { name: '回滚到此版本' })).toBeNull();

        rerender(
            <OfflineVersionHistoryDrawer
                groupId={4}
                path="_flows/example/flow.yaml"
                open
                canWrite
                onOpenChange={vi.fn()}
                onCompare={vi.fn()}
                onRollback={onRollback}
            />,
        );

        const rollbackButtons = screen.getAllByRole('button', { name: '回滚到此版本' });
        expect(rollbackButtons).toHaveLength(2);
        fireEvent.click(rollbackButtons[1]);

        expect(onRollback).toHaveBeenCalledTimes(1);
        expect(onRollback.mock.calls[0][0]).toMatchObject({
            revision: 'aaaaaaaa4444',
            message: '第一次提交',
        });
    });

    it('supports debounced server search, immediate enter/clear, page jump, and cross-page currentOnline', async () => {
        const onCompare = vi.fn();
        const remoteOnlineItem = {
            revision: 'eeee55556666',
            kind: 'COMMIT' as const,
            message: '早期线上版本',
            authorName: '王五',
            committedAt: '2026-10-01T01:00:00Z',
            dirty: false,
            publications: [{
                publishRecordId: 99,
                onlineVersion: 1,
                afterSha: 'eeee55556666',
                pushedAt: '2026-10-01T01:01:00Z',
                status: 'SUCCESS',
                currentOnline: true,
            }],
        };

        vi.mocked(getOfflineFlowVersions).mockImplementation((_groupId, _path, options) => {
            if (options?.keyword === 'marker') {
                return Promise.resolve({
                    branch: 'main',
                    total: 1,
                    page: 1,
                    size: 50,
                    currentOnline: remoteOnlineItem,
                    items: [{
                        revision: 'bbbb77778888',
                        kind: 'COMMIT' as const,
                        message: 'hit marker commit',
                        authorName: '赵六',
                        committedAt: '2026-10-15T01:00:00Z',
                        dirty: false,
                        publications: [],
                    }],
                });
            }
            if (options?.keyword === 'immediate') {
                return Promise.resolve({
                    branch: 'main',
                    total: 0,
                    page: 1,
                    size: 50,
                    currentOnline: remoteOnlineItem,
                    items: [],
                });
            }
            return Promise.resolve({
                branch: 'main',
                total: 250,
                page: options?.page ?? 1,
                size: 50,
                currentOnline: remoteOnlineItem,
                items: [
                    ...(options?.page === 1 ? [{
                        revision: 'WORKTREE',
                        kind: 'DEVELOPMENT' as const,
                        message: null,
                        authorName: null,
                        committedAt: null,
                        dirty: false,
                        publications: [],
                    }] : []),
                    {
                        revision: `commit-page-${options?.page ?? 1}`,
                        kind: 'COMMIT' as const,
                        message: `第 ${options?.page ?? 1} 页提交`,
                        authorName: '张三',
                        committedAt: '2026-11-08T01:00:00Z',
                        dirty: false,
                        publications: [],
                    },
                ],
            });
        });

        render(<OfflineVersionHistoryDrawer groupId={4} path="_flows/example/flow.yaml" open onOpenChange={vi.fn()} onCompare={onCompare} />);

        expect(await screen.findByText('第 1 页提交')).toBeTruthy();

        // Cross-page currentOnline button remains available even though currentOnline is not in page 1 items
        const compareOnlineBtn = screen.getByRole('button', { name: '与当前线上对比' });
        fireEvent.click(compareOnlineBtn);
        expect(onCompare).toHaveBeenCalledTimes(1);
        expect(onCompare.mock.calls[0][0]).toMatchObject({
            revision: 'eeee55556666',
            onlineVersion: 1,
            currentOnline: true,
        });

        // Page jump: ignores invalid input, clamps out-of-range page numbers, and jumps cleanly
        const jumpInput = screen.getByRole('textbox', { name: '跳转页码' }) as HTMLInputElement;
        const jumpButton = screen.getByRole('button', { name: '跳转' });
        fireEvent.change(jumpInput, { target: { value: 'abc' } });
        fireEvent.click(jumpButton);
        expect(screen.getByText('第 1 / 5 页')).toBeTruthy();

        fireEvent.change(jumpInput, { target: { value: '99' } });
        fireEvent.click(jumpButton);
        await waitFor(() => {
            expect(getOfflineFlowVersions).toHaveBeenLastCalledWith(4, '_flows/example/flow.yaml', {
                onlineOnly: false,
                page: 5,
                size: 50,
            });
        });
        expect(await screen.findByText('第 5 页提交')).toBeTruthy();
        expect(screen.getByText('第 5 / 5 页')).toBeTruthy();

        // Debounced server search resets page to 1 and includes keyword
        const searchInput = screen.getByRole('textbox', { name: '搜索历史版本' });
        fireEvent.change(searchInput, { target: { value: 'marker' } });
        await waitFor(() => {
            expect(getOfflineFlowVersions).toHaveBeenLastCalledWith(4, '_flows/example/flow.yaml', {
                onlineOnly: false,
                keyword: 'marker',
                page: 1,
                size: 50,
            });
        }, { timeout: 1000 });
        expect(await screen.findByText('hit marker commit')).toBeTruthy();

        // Pressing Enter submits immediately without waiting for debounce
        fireEvent.change(searchInput, { target: { value: 'immediate' } });
        fireEvent.keyDown(searchInput, { key: 'Enter' });
        await waitFor(() => {
            expect(getOfflineFlowVersions).toHaveBeenLastCalledWith(4, '_flows/example/flow.yaml', {
                onlineOnly: false,
                keyword: 'immediate',
                page: 1,
                size: 50,
            });
        });
        expect(await screen.findByText('未找到匹配的历史版本')).toBeTruthy();

        // Clear button clears keyword immediately and fetches page 1 without keyword
        fireEvent.click(screen.getByRole('button', { name: '清空搜索' }));
        await waitFor(() => {
            expect(getOfflineFlowVersions).toHaveBeenLastCalledWith(4, '_flows/example/flow.yaml', {
                onlineOnly: false,
                page: 1,
                size: 50,
            });
        });
    });
});

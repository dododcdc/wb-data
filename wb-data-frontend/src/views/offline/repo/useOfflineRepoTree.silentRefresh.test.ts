import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import * as offlineApi from '../../../api/offline';
import { getOfflineRepoTree, getOfflineRepoTreeChildren } from '../../../api/offline';
import type { OfflineRepoTreeChildrenResponse } from '../../../api/offline';
import { useAuthStore } from '../../../utils/auth';
import { useOfflineRepoTree } from './useOfflineRepoTree';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof offlineApi>('../../../api/offline');
    return {
        ...actual,
        getOfflineRepoTree: vi.fn(),
        getOfflineRepoTreeChildren: vi.fn(),
    };
});

describe('useOfflineRepoTree silent refresh', () => {
    beforeEach(() => {
        vi.mocked(getOfflineRepoTree).mockReset();
        vi.mocked(getOfflineRepoTreeChildren).mockReset();
        useAuthStore.setState({
            token: 'token',
            currentGroup: { id: 4, name: 'policy', description: '', role: 'DEVELOPER' },
            contextLoaded: true,
        });
    });

    afterEach(() => {
        vi.restoreAllMocks();
    });

    it('does not report an error when a silent directory refresh fails', async () => {
        const showError = vi.fn();
        vi.mocked(getOfflineRepoTreeChildren).mockRejectedValue(new Error('目录接口不可用'));

        const { result } = renderHook(() => useOfflineRepoTree({ groupId: 4, showError }));

        await act(async () => {
            await result.current.refreshDirectories(['_flows'], { silent: true });
        });

        expect(showError).not.toHaveBeenCalled();
    });

    it('reports the directory refresh failure when silent is not requested', async () => {
        const showError = vi.fn();
        vi.mocked(getOfflineRepoTreeChildren).mockRejectedValue(new Error('目录接口不可用'));

        const { result } = renderHook(() => useOfflineRepoTree({ groupId: 4, showError }));

        await act(async () => {
            await result.current.refreshDirectories(['_flows']);
        });

        expect(showError).toHaveBeenCalledTimes(1);
        expect(showError.mock.calls[0][1]).toBe('刷新目录失败');
    });

    it('does not report an error when a silent directory refresh falls back to a failing tree reload', async () => {
        const showError = vi.fn();
        vi.mocked(getOfflineRepoTreeChildren).mockResolvedValue(null as unknown as OfflineRepoTreeChildrenResponse);
        vi.mocked(getOfflineRepoTree).mockRejectedValue(new Error('项目树接口不可用'));

        const { result } = renderHook(() => useOfflineRepoTree({ groupId: 4, showError }));

        await act(async () => {
            await result.current.refreshDirectories(['_flows'], { silent: true });
        });

        expect(showError).not.toHaveBeenCalled();
    });

    it('does not report an error when a silent tree reload fails', async () => {
        const showError = vi.fn();
        vi.mocked(getOfflineRepoTreeChildren).mockRejectedValue(new Error('项目树接口不可用'));

        const { result } = renderHook(() => useOfflineRepoTree({ groupId: 4, showError }));

        await act(async () => {
            await result.current.refreshRepoTree({ silent: true });
        });

        expect(showError).not.toHaveBeenCalled();
    });

    it('reports the tree read failure when a tree reload is not silent', async () => {
        const showError = vi.fn();
        vi.mocked(getOfflineRepoTreeChildren).mockRejectedValue(new Error('项目树接口不可用'));

        const { result } = renderHook(() => useOfflineRepoTree({ groupId: 4, showError }));

        await act(async () => {
            await result.current.refreshRepoTree();
        });

        expect(showError).toHaveBeenCalledTimes(1);
        expect(showError.mock.calls[0][1]).toBe('项目树读取失败');
    });
});

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ComponentProps } from 'react';
import { TooltipProvider } from '../../../components/ui/tooltip';
import { QueryToolbar } from './QueryToolbar';

afterEach(cleanup);

function renderToolbar(overrides: Partial<ComponentProps<typeof QueryToolbar>> = {}) {
    const props: ComponentProps<typeof QueryToolbar> = {
        sidebarCollapsed: false,
        hasHiddenMetadataHint: false,
        toggleSidebar: vi.fn(),
        isMac: true,
        selectedDsId: '1',
        selectedDsQueryReadOnly: false,
        defaultDsId: null,
        toggleDefaultDataSource: vi.fn(),
        dataSourceOptions: [{ value: '1', label: 'prod_mysql' }],
        selectedDsOption: { value: '1', label: 'prod_mysql' },
        applySelectedDataSource: vi.fn(),
        setDsKeyword: vi.fn(),
        loadingDs: false,
        loadingDsMore: false,
        dsHasMore: false,
        loadMoreDataSources: vi.fn(),
        dsKeyword: '',
        databaseOptions: [{ value: 'prod', label: 'prod' }],
        selectedDb: 'prod',
        selectedDbOption: { value: 'prod', label: 'prod' },
        setSelectedDb: vi.fn(),
        setDbKeyword: vi.fn(),
        loadingDatabases: false,
        dbKeyword: '',
        handleFormat: vi.fn(),
        handleRunQuery: vi.fn(),
        queryLoadingVisible: false,
        ...overrides,
    };
    render(<TooltipProvider><QueryToolbar {...props} /></TooltipProvider>);
}

describe('QueryToolbar', () => {
    it('shows the read-only badge only when the selected datasource has queryReadOnly enabled', () => {
        renderToolbar({ selectedDsQueryReadOnly: true });
        expect(screen.getByTestId('query-readonly-badge').textContent).toContain('仅只读');

        cleanup();
        renderToolbar({ selectedDsQueryReadOnly: false });
        expect(screen.queryByTestId('query-readonly-badge')).toBeNull();
    });

    it('renders stop button only while query is executing and invokes handleCancelQuery', () => {
        const handleCancelQuery = vi.fn();
        renderToolbar({ loadingQuery: false, handleCancelQuery });
        expect(screen.queryByRole('button', { name: '停止执行' })).toBeNull();

        cleanup();
        renderToolbar({ loadingQuery: true, queryLoadingVisible: true, handleCancelQuery });
        const stopButton = screen.getByRole('button', { name: '停止执行' });
        fireEvent.click(stopButton);
        expect(handleCancelQuery).toHaveBeenCalledTimes(1);
    });
});

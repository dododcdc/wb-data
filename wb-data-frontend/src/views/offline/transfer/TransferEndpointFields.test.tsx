import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { DataSource } from '../../../api/datasource';
import { EndpointFields } from './TransferEndpointFields';
import type { TransferEndpointMetadataState, TransferPagedResource } from './useTransferMetadata';
import type { TransferConfig, TransferWriteMode } from './transferTypes';

function pagedResource<T>(data: T[]): TransferPagedResource<T> {
    return {
        data,
        loading: false,
        loadingMore: false,
        hasMore: false,
        error: null,
        retry: vi.fn(),
        search: vi.fn(),
        loadMore: vi.fn(),
    };
}

function endpointMetadata(): TransferEndpointMetadataState {
    return {
        databases: { data: [], loading: false, error: null, retry: vi.fn() },
        tables: pagedResource([]),
        metadata: { data: null, loading: false, error: null, retry: vi.fn() },
    };
}

function targetConfig(writeMode?: TransferWriteMode): TransferConfig {
    return {
        source: { dataSourceId: 1, dataSourceType: 'MYSQL', database: 'source_db', table: 'orders' },
        target: { dataSourceId: 2, dataSourceType: 'MYSQL', database: 'target_db', table: 'orders_target', writeMode },
        fieldMappings: [],
        partitions: [],
    };
}

function renderTargetFields(config: TransferConfig, writeModes: Array<{ value: TransferWriteMode; label: string }>) {
    return render(
        <EndpointFields
            side="target"
            title="目标"
            config={config}
            dataSources={[] as DataSource[]}
            dataSourceSearch={pagedResource([] as DataSource[])}
            metadata={endpointMetadata()}
            databaseUnavailable={false}
            onSelectDataSource={vi.fn()}
            onSelectDatabase={vi.fn()}
            onSelectTable={vi.fn()}
            onPatch={vi.fn()}
            writeModes={writeModes}
        />,
    );
}

afterEach(() => {
    cleanup();
});

describe('EndpointFields target write mode', () => {
    it('shows the Chinese label before the target metadata is loaded', () => {
        renderTargetFields(targetConfig('append'), []);

        const writeMode = screen.getByLabelText('写入方式');
        expect(writeMode.textContent).toContain('追加写入');
        expect(writeMode.textContent).not.toContain('append');
        expect(writeMode.textContent).not.toContain('Append');
    });

    it('falls back to the raw value for an unknown legacy write mode', () => {
        renderTargetFields(targetConfig('legacy_mode' as TransferWriteMode), []);

        const writeMode = screen.getByLabelText('写入方式');
        expect(writeMode.textContent).toContain('legacy_mode');
        expect(writeMode.textContent).not.toContain('undefined');
    });
});

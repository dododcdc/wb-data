import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';

import { DataSourceSelect, type DataSourceOption } from './DataSourceSelect';

const DATASOURCE_OPTIONS: DataSourceOption[] = [
    { label: 'ec_mysql', value: '1', type: 'MYSQL' },
    { label: 'ec_hive', value: '2', type: 'HIVE' },
    { label: 'crm_clickhouse', value: '3', type: 'CLICKHOUSE' },
    { label: 'verify_transfer_sql_pg', value: '4', type: 'POSTGRESQL' },
    { label: 'legacy_oracle', value: '5', type: 'ORACLE' },
];

afterEach(() => {
    cleanup();
});

describe('DataSourceSelect', () => {
    it('shows the selected datasource type icon when collapsed and switches to search icon when open', async () => {
        const { container } = render(
            <DataSourceSelect
                options={DATASOURCE_OPTIONS}
                value="1"
                selectedOption={DATASOURCE_OPTIONS[0]}
                size="compact"
                ariaLabel="数据源选择"
            />,
        );

        const triggerWrapper = container.querySelector('.border-input');
        expect(triggerWrapper?.querySelector('[data-datasource-type="mysql"]')).toBeTruthy();
        expect(triggerWrapper?.querySelector('.lucide-search')).toBeNull();

        fireEvent.click(screen.getByRole('button'));
        expect(await screen.findByRole('listbox')).toBeTruthy();
        expect(triggerWrapper?.querySelector('[data-datasource-type="mysql"]')).toBeNull();
        expect(triggerWrapper?.querySelector('.lucide-search')).toBeTruthy();

        const input = screen.getByRole('combobox', { name: '数据源选择' });
        fireEvent.keyDown(input, { key: 'Escape' });
        expect(triggerWrapper?.querySelector('[data-datasource-type="mysql"]')).toBeTruthy();
        expect(triggerWrapper?.querySelector('.lucide-search')).toBeNull();
    });

    it('renders aligned icon badges with type tooltips in the dropdown instead of text tags', async () => {
        render(
            <DataSourceSelect
                options={DATASOURCE_OPTIONS}
                value="1"
                selectedOption={DATASOURCE_OPTIONS[0]}
                ariaLabel="数据源选择"
            />,
        );

        fireEvent.click(screen.getByRole('button'));
        const listbox = await screen.findByRole('listbox');

        expect(within(listbox).getByTitle('MySQL').getAttribute('data-datasource-type')).toBe('mysql');
        expect(within(listbox).getByTitle('Hive').getAttribute('data-datasource-type')).toBe('hive');
        expect(within(listbox).getByTitle('ClickHouse').getAttribute('data-datasource-type')).toBe('clickhouse');
        expect(within(listbox).getByTitle('PostgreSQL').getAttribute('data-datasource-type')).toBe('postgresql');
        expect(within(listbox).getByTitle('Oracle').getAttribute('data-datasource-type')).toBe('oracle');

        expect(within(listbox).queryByText('MYSQL')).toBeNull();
        expect(within(listbox).queryByText('CLICKHOUSE')).toBeNull();
        expect(within(listbox).queryByText('POSTGRESQL')).toBeNull();
    });

    it('keeps the default search icon when options do not specify a datasource type', () => {
        const dbOptions: DataSourceOption[] = [
            { label: 'ecommerce_demo', value: 'ecommerce_demo' },
        ];

        const { container } = render(
            <DataSourceSelect
                options={dbOptions}
                value="ecommerce_demo"
                selectedOption={dbOptions[0]}
                size="compact"
                ariaLabel="数据库选择"
            />,
        );

        const triggerWrapper = container.querySelector('.border-input');
        expect(triggerWrapper?.querySelector('.lucide-search')).toBeTruthy();
        expect(triggerWrapper?.querySelector('[data-datasource-type]')).toBeNull();
    });
});

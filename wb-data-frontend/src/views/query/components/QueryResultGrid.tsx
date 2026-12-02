import { memo, useMemo } from 'react';
import type { QueryResult } from '../../../api/query';
import { DataList, type DataListColumn } from '../../../components/ui/list/DataList';

function formatCellText(rawValue: unknown): string {
    if (typeof rawValue === 'object' && rawValue !== null) {
        try {
            return JSON.stringify(rawValue);
        } catch {
            return String(rawValue);
        }
    }
    return String(rawValue);
}

export const QueryResultGrid = memo(function QueryResultGrid({ result }: { result: QueryResult }) {
    const columns: DataListColumn<Record<string, unknown>>[] = useMemo(
        () => result.columns.map((column, index) => ({
            key: `${column.name}-${index}`,
            header: (
                <div className="th-content">
                    <span className="th-name">{column.name}</span>
                    <span className="th-type">{column.type}</span>
                </div>
            ),
            truncate: true,
            cell: (row) => {
                const rawValue = row[column.name];
                if (rawValue === null || rawValue === undefined) {
                    return <span className="query-cell-null" title="NULL">NULL</span>;
                }
                const value = formatCellText(rawValue);
                return <span title={value}>{value}</span>;
            },
        })),
        [result.columns],
    );

    return (
        <DataList
            rows={result.rows}
            columns={columns}
            rowKey={(_row, index) => index}
            ariaLabel="SQL 查询结果"
            minWidth="100%"
            className="wb-query-data-grid"
        />
    );
});

import { describe, expect, it, vi } from 'vitest';
import type { SqlCompletionContextSnapshot } from '../completion/createSqlCompletionProvider';
import { formatCopiedColumns, resolveTableHoverTarget } from './sqlTableHoverTarget';

function createSnapshot(overrides?: Partial<SqlCompletionContextSnapshot>): SqlCompletionContextSnapshot {
    return {
        scopeKey: 'test:1',
        activeDb: 'crm_demo',
        databases: ['crm_demo', 'ods'],
        tables: [
            { name: 'orders', type: 'TABLE', remarks: '订单主表' },
            { name: 'users', type: 'TABLE', remarks: '用户表' },
        ],
        dialectMetadata: null,
        loadTablesForDatabase: vi.fn(async () => []),
        loadColumnsForTable: vi.fn(async () => []),
        getCachedColumns: vi.fn(() => undefined),
        ...overrides,
    };
}

describe('sqlTableHoverTarget', () => {
    it('resolves bare tables, db.table, quoted identifiers, and CTEs with optional alias', () => {
        const snapshot = createSnapshot();

        const sql1 = 'SELECT o.order_id FROM crm_demo.orders o JOIN ods.order_items oi ON o.order_id = oi.order_id';
        const onOrders = resolveTableHoverTarget(sql1, 1, sql1.indexOf('orders') + 2, snapshot);
        expect(onOrders).toMatchObject({
            kind: 'table',
            databaseName: 'crm_demo',
            tableName: 'orders',
            displayName: 'crm_demo.orders',
            alias: 'o',
            remarks: '订单主表',
        });

        const sql2 = 'SELECT * FROM `ods`.`order_items`';
        const onQuoted = resolveTableHoverTarget(sql2, 1, sql2.indexOf('order_items') + 3, snapshot);
        expect(onQuoted).toMatchObject({
            kind: 'table',
            databaseName: 'ods',
            tableName: 'order_items',
            displayName: 'ods.order_items',
        });

        const sql3 = 'WITH cte_orders AS (SELECT order_id FROM orders) SELECT * FROM cte_orders co';
        const onCte = resolveTableHoverTarget(sql3, 1, sql3.lastIndexOf('cte_orders') + 3, snapshot);
        expect(onCte).toMatchObject({
            kind: 'cte',
            tableName: 'cte_orders',
            displayName: 'cte_orders',
            alias: 'co',
        });
    });

    it('ignores bare aliases, column names, comments, and string literals', () => {
        const snapshot = createSnapshot();
        const sql = [
            '-- orders in comment',
            "SELECT o.order_id, 'orders' FROM orders o WHERE o.status = 'PAID'",
        ].join('\n');

        expect(resolveTableHoverTarget(sql, 1, 5, snapshot)).toBeNull();
        expect(resolveTableHoverTarget(sql, 2, sql.split('\n')[1].indexOf('o.order_id') + 1, snapshot)).toBeNull();
        expect(resolveTableHoverTarget(sql, 2, sql.split('\n')[1].indexOf('o.order_id') + 4, snapshot)).toBeNull();
        expect(resolveTableHoverTarget(sql, 2, sql.split('\n')[1].indexOf("'orders'") + 3, snapshot)).toBeNull();
    });

    it('formats copied columns as single-line comma-separated list with optional alias', () => {
        expect(formatCopiedColumns(['order_id', 'user_id', 'total_amount'])).toBe(
            'order_id, user_id, total_amount',
        );
        expect(formatCopiedColumns(['order_id', 'user_id'], 'o')).toBe(
            'o.order_id, o.user_id',
        );
    });
});

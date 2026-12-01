import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ResolvedSourceColumn } from '../completion/sqlSourceColumnResolver';
import { SqlTableHoverCard } from './SqlTableHoverCard';
import type { SqlTableHoverCardState } from './useSqlTableHoverCard';

function makeColumns(count: number): ResolvedSourceColumn[] {
    return Array.from({ length: count }, (_, idx) => ({
        name: `col_${idx + 1}`,
        type: idx === 0 ? 'BIGINT' : 'VARCHAR',
        nullable: idx !== 0,
        primaryKey: idx === 0,
        remarks: idx === 0 ? '主键ID' : `字段说明 ${idx + 1}`,
        originLabel: 'crm_demo.orders',
    }));
}

function makeCardState(columns: ResolvedSourceColumn[], alias?: string): SqlTableHoverCardState {
    return {
        candidate: {
            kind: 'table',
            databaseName: 'crm_demo',
            tableName: 'orders',
            displayName: 'crm_demo.orders',
            alias,
            remarks: '订单主表',
            tableType: 'TABLE',
            targetKey: 'table:crm_demo.orders:1:15',
            lineNumber: 1,
            startColumn: 15,
            endColumn: 21,
        },
        anchorRect: { left: 120, top: 100, bottom: 120 },
        loading: false,
        columns,
        error: null,
    };
}

describe('SqlTableHoverCard', () => {
    afterEach(() => {
        cleanup();
        vi.restoreAllMocks();
    });

    it('renders columns, supports Shift-range selection, locks interaction, and copies selected columns with optional alias', async () => {
        const writeText = vi.fn().mockResolvedValue(undefined);
        Object.defineProperty(navigator, 'clipboard', {
            value: { writeText },
            configurable: true,
        });

        const onClose = vi.fn();
        const onInteractionLockChange = vi.fn();

        render(
            <SqlTableHoverCard
                state={makeCardState(makeColumns(10), 'o')}
                onClose={onClose}
                onMouseEnter={vi.fn()}
                onMouseLeave={vi.fn()}
                onInteractionLockChange={onInteractionLockChange}
            />,
        );

        expect(screen.getByText('crm_demo.orders')).toBeTruthy();
        expect(screen.getByText('10 列')).toBeTruthy();

        // 超过 8 列时展示筛选框并可过滤
        const searchInput = screen.getByLabelText('筛选字段名或注释');
        fireEvent.change(searchInput, { target: { value: 'col_10' } });
        expect(screen.getByText('col_10')).toBeTruthy();
        expect(screen.queryByText('col_2')).toBeNull();
        fireEvent.click(screen.getByLabelText('清空筛选'));

        // 点击第 1 列后再 Shift+点击第 3 列，连续选中 col_1, col_2, col_3
        fireEvent.click(screen.getByText('col_1'));
        fireEvent.click(screen.getByText('col_3'), { shiftKey: true });

        expect(onInteractionLockChange).toHaveBeenLastCalledWith(true);
        expect(screen.getByRole('button', { name: '复制已选 (3)' })).toBeTruthy();
        expect(screen.queryByRole('button', { name: '复制全部' })).toBeNull();

        // 勾选带别名后复制已选
        fireEvent.click(screen.getByText('带别名 (o.)'));
        fireEvent.click(screen.getByRole('button', { name: '复制已选 (3)' }));

        await waitFor(() => {
            expect(writeText).toHaveBeenCalledWith('o.col_1, o.col_2, o.col_3');
        });

        // 不带别名并全选后，按钮切回“复制全部”并复制全部字段
        fireEvent.click(screen.getByText('带别名 (o.)'));
        fireEvent.click(screen.getByRole('button', { name: '全选' }));
        expect(screen.queryByRole('button', { name: /复制已选/ })).toBeNull();
        fireEvent.click(screen.getByRole('button', { name: '复制全部' }));
        await waitFor(() => {
            expect(writeText).toHaveBeenLastCalledWith(
                'col_1, col_2, col_3, col_4, col_5, col_6, col_7, col_8, col_9, col_10',
            );
        });

        // 单行快捷复制按钮
        fireEvent.click(screen.getByLabelText('复制字段 col_2'));
        await waitFor(() => {
            expect(writeText).toHaveBeenLastCalledWith('col_2');
        });

        // Escape 关闭卡片
        fireEvent.keyDown(document, { key: 'Escape' });
        expect(onClose).toHaveBeenCalledTimes(1);
    });

    it('hides filter box when table has 8 or fewer columns and closes on close button', () => {
        const onClose = vi.fn();
        render(
            <SqlTableHoverCard
                state={makeCardState(makeColumns(5))}
                onClose={onClose}
                onMouseEnter={vi.fn()}
                onMouseLeave={vi.fn()}
                onInteractionLockChange={vi.fn()}
            />,
        );

        expect(screen.queryByLabelText('筛选字段名或注释')).toBeNull();
        expect(screen.getByRole('button', { name: '复制全部' })).toBeTruthy();

        fireEvent.click(screen.getByLabelText('关闭字段卡片'));
        expect(onClose).toHaveBeenCalledTimes(1);
    });

    it('loads and copies CREATE TABLE DDL for tables, handles errors gracefully, and hides DDL button for CTEs', async () => {
        const writeText = vi.fn().mockResolvedValue(undefined);
        Object.defineProperty(navigator, 'clipboard', {
            value: { writeText },
            configurable: true,
        });

        const loadDdl = vi.fn().mockResolvedValue('CREATE TABLE crm_demo.orders (order_id BIGINT);');
        const { rerender } = render(
            <SqlTableHoverCard
                state={makeCardState(makeColumns(3))}
                onClose={vi.fn()}
                onMouseEnter={vi.fn()}
                onMouseLeave={vi.fn()}
                onInteractionLockChange={vi.fn()}
                onLoadTableDdl={loadDdl}
            />,
        );

        fireEvent.click(screen.getByRole('button', { name: '复制建表语句' }));
        await waitFor(() => {
            expect(loadDdl).toHaveBeenCalledTimes(1);
            expect(writeText).toHaveBeenCalledWith('CREATE TABLE crm_demo.orders (order_id BIGINT);');
            expect(screen.getByText('已复制 DDL')).toBeTruthy();
        });

        const failingLoadDdl = vi.fn().mockRejectedValue(new Error('network error'));
        rerender(
            <SqlTableHoverCard
                state={{
                    ...makeCardState(makeColumns(3)),
                    candidate: {
                        ...makeCardState(makeColumns(3)).candidate,
                        targetKey: 'table:crm_demo.orders:2:1',
                    },
                }}
                onClose={vi.fn()}
                onMouseEnter={vi.fn()}
                onMouseLeave={vi.fn()}
                onInteractionLockChange={vi.fn()}
                onLoadTableDdl={failingLoadDdl}
            />,
        );

        fireEvent.click(screen.getByRole('button', { name: '复制建表语句' }));
        await waitFor(() => {
            expect(screen.getByText('获取失败')).toBeTruthy();
        });

        rerender(
            <SqlTableHoverCard
                state={{
                    ...makeCardState(makeColumns(2)),
                    candidate: {
                        ...makeCardState(makeColumns(2)).candidate,
                        kind: 'cte',
                        targetKey: 'cte:orders_cte:1:1',
                    },
                }}
                onClose={vi.fn()}
                onMouseEnter={vi.fn()}
                onMouseLeave={vi.fn()}
                onInteractionLockChange={vi.fn()}
                onLoadTableDdl={loadDdl}
            />,
        );

        expect(screen.queryByRole('button', { name: '复制建表语句' })).toBeNull();
    });
});

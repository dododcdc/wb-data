import * as fc from 'fast-check';
import { describe, expect, it } from 'vitest';

import { reconcileTargetMappings } from './transferMapping';
import type { TransferConfig, TransferFieldMapping } from './transferTypes';
import { validateTransferConfig } from './transferValidation';

const colArb = fc.constantFrom('id', 'name', 'amount', 'dt', 'status', 'created_at');

const mappingArb = fc.record<TransferFieldMapping>({
    target: colArb,
    kind: fc.constantFrom('source_field', 'static_value', 'source_expression'),
    source: fc.option(colArb, { nil: undefined }),
    value: fc.option(fc.constantFrom('1', 'abc'), { nil: undefined }),
    expression: fc.option(fc.constantFrom('UPPER(name)', 'id + 1'), { nil: undefined }),
});

describe('transferMapping & validation properties', () => {
    it('reconcileTargetMappings is idempotent and preserves custom & stale mappings', () => {
        fc.assert(
            fc.property(
                fc.array(mappingArb, { maxLength: 8 }),
                fc.uniqueArray(colArb, { maxLength: 6 }),
                fc.uniqueArray(colArb, { maxLength: 6 }),
                (rawMappings, sourceCols, targetCols) => {
                    // Deduplicate initial mappings by target
                    const current = Array.from(
                        new Map(rawMappings.map((m) => [m.target, m])).values(),
                    );
                    const once = reconcileTargetMappings(current, sourceCols, targetCols);
                    const twice = reconcileTargetMappings(once, sourceCols, targetCols);
                    expect(twice).toEqual(once);

                    const targetSet = new Set<string>(targetCols);
                    for (const stale of current.filter((m) => !targetSet.has(m.target))) {
                        expect(once).toContainEqual(stale);
                    }
                    for (const custom of current.filter(
                        (m) => targetSet.has(m.target) && m.kind !== 'source_field',
                    )) {
                        expect(once).toContainEqual(custom);
                    }
                },
            ),
            { numRuns: 200 },
        );
    });

    it('validateTransferConfig rejects whitespace-only mappings and overwrite_table on partitioned Hive targets', () => {
        fc.assert(
            fc.property(fc.constantFrom('', ' ', '\t\n '), (blankValue) => {
                const config: TransferConfig = {
                    source: { dataSourceId: 1, dataSourceType: 'MYSQL', database: 'demo', table: 'orders' },
                    target: {
                        dataSourceId: 2,
                        dataSourceType: 'MYSQL',
                        database: 'demo',
                        table: 'orders_target',
                        writeMode: 'append',
                    },
                    fieldMappings: [{ target: 'id', kind: 'static_value', value: blankValue }],
                };
                const result = validateTransferConfig(config, ['id'], []);
                expect(result.valid).toBe(false);
                expect(result.unmappedTargetColumns).toContain('id');
            }),
            { numRuns: 30 },
        );

        const hiveOverwriteTablePartitioned: TransferConfig = {
            source: { dataSourceId: 1, dataSourceType: 'MYSQL', database: 'demo', table: 'orders' },
            target: {
                dataSourceId: 2,
                dataSourceType: 'HIVE',
                database: 'dw',
                table: 'dwd_orders',
                writeMode: 'overwrite_table',
            },
            fieldMappings: [{ target: 'id', kind: 'source_field', source: 'id' }],
        };
        const hiveResult = validateTransferConfig(hiveOverwriteTablePartitioned, ['id'], ['dt']);
        expect(hiveResult.valid).toBe(false);
        expect(hiveResult.errors).toContain('分区表不支持覆盖整表，请改用覆盖分区或追加写入');
    });
});

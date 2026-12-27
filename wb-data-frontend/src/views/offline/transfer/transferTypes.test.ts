import { describe, expect, it } from 'vitest';

import type {
    TransferConfig,
    TransferFieldMapping,
    TransferMappingKind,
    TransferWriteMode,
} from './transferTypes';
import type { OfflineFlowNode, SaveOfflineFlowNodeRequest } from '@/api/offline';
import {
    getTransferWriteModeLabel,
    getTransferWriteModes,
    transferMappingKinds,
    TRANSFER_WRITE_MODE_LABELS,
} from './transferTypes';

describe('transfer types', () => {
    it('uses the backend JSON contract for a transfer configuration', () => {
        const kind: TransferMappingKind = 'source_expression';
        const writeMode: TransferWriteMode = 'append';
        const mapping: TransferFieldMapping = {
            target: 'dayno',
            kind,
            expression: "date_format(date_key, '%Y%m%d')",
        };
        const transfer: TransferConfig = {
            source: {
                dataSourceId: 1,
                dataSourceType: 'MYSQL',
                database: 'source_db',
                table: 'orders',
                where: "id = '12323'",
            },
            target: {
                dataSourceId: 2,
                dataSourceType: 'HIVE',
                database: 'target_db',
                table: 'dwd_orders',
                writeMode,
            },
            fieldMappings: [mapping],
            partitions: [],
        };

        const node = {
            taskId: 'transfer_orders',
            kind: 'TRANSFER',
            transfer,
        } satisfies OfflineFlowNode;
        const saveRequest = node satisfies SaveOfflineFlowNodeRequest;

        expect(JSON.stringify(saveRequest)).not.toContain('scriptPath');
        expect(JSON.stringify(saveRequest)).not.toContain('scriptContent');
        expect(transfer).toMatchObject({
            source: { dataSourceId: 1, table: 'orders' },
            target: { writeMode: 'append' },
            fieldMappings: [{ kind: 'source_expression' }],
        });
        expect(transferMappingKinds).toContain('source_expression');
        expect(getTransferWriteModes(false)).toEqual(['append', 'overwrite_table']);
        expect(getTransferWriteModes(true)).toEqual(['append', 'overwrite_partition']);
    });

    it('labels every backend write mode in Chinese', () => {
        expect(Object.keys(TRANSFER_WRITE_MODE_LABELS)).toEqual([
            'append',
            'overwrite_table',
            'overwrite_partition',
        ]);
        expect(TRANSFER_WRITE_MODE_LABELS).toEqual({
            append: '追加写入',
            overwrite_table: '覆盖整表',
            overwrite_partition: '覆盖分区',
        });
        expect(getTransferWriteModeLabel('append')).toBe('追加写入');
        expect(getTransferWriteModeLabel('overwrite_table')).toBe('覆盖整表');
        expect(getTransferWriteModeLabel('overwrite_partition')).toBe('覆盖分区');
    });

    it('keeps an unknown write mode readable and ignores empty values', () => {
        expect(getTransferWriteModeLabel('legacy_mode')).toBe('legacy_mode');
        expect(getTransferWriteModeLabel(undefined)).toBe('');
        expect(getTransferWriteModeLabel(null)).toBe('');
        expect(getTransferWriteModeLabel('')).toBe('');
    });
});

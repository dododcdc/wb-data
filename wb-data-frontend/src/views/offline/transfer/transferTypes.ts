import type {
    TransferDataSourceType,
    TransferMappingKind,
    TransferNonPartitionedWriteMode,
    TransferWriteMode,
} from '@/types/transfer';

export type {
    TransferConfig,
    TransferDataSourceType,
    TransferEndpointConfig,
    TransferFieldMapping,
    TransferMappingKind,
    TransferNonPartitionedWriteMode,
    TransferPartitionMapping,
    TransferWriteMode,
} from '@/types/transfer';

export const transferMappingKinds: TransferMappingKind[] = [
    'source_field',
    'static_value',
    'source_expression',
];

const nonPartitionedTransferWriteModes: TransferNonPartitionedWriteMode[] = [
    'append',
    'overwrite_table',
];

const partitionedTransferWriteModes: TransferWriteMode[] = [
    'append',
    'overwrite_partition',
];

export function getTransferWriteModes(hasPartitionMappings: boolean): readonly TransferWriteMode[] {
    return hasPartitionMappings ? partitionedTransferWriteModes : nonPartitionedTransferWriteModes;
}

export const TRANSFER_WRITE_MODE_LABELS: Record<TransferWriteMode, string> = {
    append: '追加写入',
    overwrite_table: '覆盖整表',
    overwrite_partition: '覆盖分区',
};

export function getTransferWriteModeLabel(value?: string | null): string {
    if (!value) return '';
    return TRANSFER_WRITE_MODE_LABELS[value as TransferWriteMode] ?? value;
}

export const MAX_TRANSFER_SQL_STATEMENTS = 5;

export function supportsTransferSql(type: TransferDataSourceType): boolean {
    return type === 'MYSQL' || type === 'POSTGRESQL' || type === 'CLICKHOUSE';
}

import type { BackfillBatchStatus, BackfillBatchSummary, BackfillItemStatus } from '../../api/backfill';
import { formatLocalDateTime, parseLocalDateTime } from '../../lib/dateTime';

export type PillTone = 'success' | 'danger' | 'warning' | 'info' | 'neutral';

export const BATCH_STATUS_META: Record<BackfillBatchStatus, { label: string; tone: PillTone }> = {
    RUNNING: { label: '补数中', tone: 'info' },
    PAUSED: { label: '已暂停', tone: 'warning' },
    COMPLETED: { label: '已完成', tone: 'success' },
    PARTIAL_FAILED: { label: '部分失败', tone: 'warning' },
    FAILED: { label: '失败', tone: 'danger' },
    CANCELLED: { label: '已取消', tone: 'neutral' },
};

export const ITEM_STATUS_META: Record<BackfillItemStatus, { label: string; tone: PillTone }> = {
    PENDING: { label: '待执行', tone: 'neutral' },
    RUNNING: { label: '运行中', tone: 'info' },
    SUCCESS: { label: '成功', tone: 'success' },
    FAILED: { label: '失败', tone: 'danger' },
    SKIPPED: { label: '已跳过', tone: 'warning' },
    CANCELLED: { label: '已取消', tone: 'neutral' },
};

export function formatSchedulePeriodBadge(period: string | null | undefined): string {
    switch ((period ?? '').toUpperCase()) {
        case 'HOURLY':
            return '小时';
        case 'DAILY':
            return '每日';
        case 'WEEKLY':
            return '每周';
        case 'MONTHLY':
            return '每月';
        case 'YEARLY':
            return '每年';
        case 'CUSTOM':
            return '自定义';
        case 'MANUAL_DAILY':
            return '无调度';
        default:
            return '定时';
    }
}

export function formatBackfillTime(raw: string | null): string {
    if (!raw) return '—';
    const parsed = parseLocalDateTime(raw) ?? new Date(raw);
    if (Number.isNaN(parsed.getTime())) return raw;
    return formatLocalDateTime(parsed);
}

export function canRetryBackfillBatch(batch: BackfillBatchSummary | null, canOperate: boolean): boolean {
    return Boolean(
        canOperate
        && batch
        && batch.status !== 'RUNNING'
        && (batch.failedItems > 0 || batch.skippedItems > 0 || batch.cancelledItems > 0),
    );
}

// wb-data-frontend/src/views/offline/formatUtils.ts

import type { OfflineExecutionDetail, OfflineExecutionTaskRun } from '../../../api/offline';
import { getExecutionPresentation, isRunningStatus } from '../../../components/execution/executionPresentation';

const dateFormatter = new Intl.DateTimeFormat('zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
});

function pad2(value: number) {
    return String(value).padStart(2, '0');
}

function parseValidDate(value: string | number | null | undefined): Date | null {
    if (value == null || value === '') return null;
    const date = typeof value === 'number' ? new Date(value) : new Date(value);
    return Number.isNaN(date.getTime()) ? null : date;
}

function formatLocalDayKey(date: Date) {
    return `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())}`;
}

function formatLocalTimeOnly(date: Date) {
    return `${pad2(date.getHours())}:${pad2(date.getMinutes())}:${pad2(date.getSeconds())}`;
}

export function buildExecutionDetailHref(executionId: string, taskId?: string | null): string {
    const base = `/offline/executions/${encodeURIComponent(executionId)}`;
    const normalizedTaskId = taskId?.trim();
    return normalizedTaskId ? `${base}?taskId=${encodeURIComponent(normalizedTaskId)}` : base;
}

export function formatFullDateTime(value: string | number | null | undefined): string {
    const date = parseValidDate(value);
    if (!date) return '—';
    return `${formatLocalDayKey(date)} ${formatLocalTimeOnly(date)}`;
}

export function formatCompactDateTime(value: string | number | null | undefined): string {
    const date = parseValidDate(value);
    if (!date) return '—';
    return `${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ${formatLocalTimeOnly(date)}`;
}

export function formatDurationMs(durationMs: number | null | undefined): string {
    if (durationMs == null || !Number.isFinite(durationMs) || durationMs < 0) return '—';
    if (durationMs < 1000) return `${Math.round(durationMs)}ms`;
    const seconds = durationMs / 1000;
    if (seconds < 60) {
        return `${seconds.toFixed(1).replace(/\.0$/, '')}s`;
    }
    const totalSeconds = Math.floor(seconds);
    const minutes = Math.floor(totalSeconds / 60);
    const remainingSeconds = totalSeconds % 60;
    if (minutes < 60) {
        return `${minutes}m ${remainingSeconds}s`;
    }
    const hours = Math.floor(minutes / 60);
    const remainingMinutes = minutes % 60;
    return `${hours}h ${remainingMinutes}m ${remainingSeconds}s`;
}

export function formatTaskExecutionTime(
    startDate: string | null | undefined,
    endDate: string | null | undefined,
    status: string | null | undefined,
): { display: string; tooltip: string } {
    const start = parseValidDate(startDate);
    const end = parseValidDate(endDate);

    if (start && end) {
        const sameDay = formatLocalDayKey(start) === formatLocalDayKey(end);
        const startText = sameDay
            ? formatLocalTimeOnly(start)
            : `${pad2(start.getMonth() + 1)}-${pad2(start.getDate())} ${formatLocalTimeOnly(start)}`;
        const endText = sameDay
            ? formatLocalTimeOnly(end)
            : `${pad2(end.getMonth() + 1)}-${pad2(end.getDate())} ${formatLocalTimeOnly(end)}`;
        return {
            display: `${startText} → ${endText}`,
            tooltip: `${formatFullDateTime(start.getTime())} → ${formatFullDateTime(end.getTime())}`,
        };
    }

    if (start) {
        const suffix = isRunningStatus(status) ? '进行中' : '—';
        return {
            display: `${formatLocalTimeOnly(start)} → ${suffix}`,
            tooltip: `${formatFullDateTime(start.getTime())} → ${suffix}`,
        };
    }

    if (end) {
        return {
            display: `— → ${formatLocalTimeOnly(end)}`,
            tooltip: `— → ${formatFullDateTime(end.getTime())}`,
        };
    }

    return {
        display: '—',
        tooltip: '暂无执行时间',
    };
}

export interface ExecutionFailureBannerModel {
    title: string;
    summary: string | null;
    exitCode: number | null;
    targetTaskId: string | null;
    actionLabel: string;
}

export function getExecutionFailureBannerModel(
    detail: OfflineExecutionDetail,
    visibleTaskRuns: OfflineExecutionTaskRun[],
): ExecutionFailureBannerModel | null {
    const shouldShow = detail.status === 'FAILED'
        || detail.status === 'WARNING'
        || (detail.status === 'KILLED' && Boolean(detail.errorSummary?.trim()));
    if (!shouldShow) return null;

    const strictFailed = visibleTaskRuns.filter((task) => task.status === 'FAILED');
    const failedTasks = strictFailed.length > 0
        ? strictFailed
        : visibleTaskRuns.filter((task) => getExecutionPresentation(task.status).dotTone === 'failed');
    const primaryFailedTask = failedTasks[0] ?? null;

    const title = failedTasks.length === 1
        ? `任务执行失败：节点「${primaryFailedTask.taskId}」执行失败`
        : failedTasks.length > 1
            ? `任务执行失败：节点「${primaryFailedTask.taskId}」等共 ${failedTasks.length} 个节点失败`
            : '任务执行失败';

    const summary = detail.errorSummary?.trim() || primaryFailedTask?.errorMessage?.trim() || null;
    const exitCode = primaryFailedTask?.exitCode ?? failedTasks.find((task) => task.exitCode != null)?.exitCode ?? null;
    const targetTaskId = primaryFailedTask ? primaryFailedTask.taskId : null;

    return {
        title,
        summary,
        exitCode,
        targetTaskId,
        actionLabel: primaryFailedTask ? '查看失败日志' : '查看全部日志',
    };
}

export function formatDateTime(value: string | null | undefined) {
    if (!value) return '—';
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return value;
    return dateFormatter.format(date).replace(/\//g, '-');
}

export function formatDuration(start: string | null, end: string | null) {
    if (!start || !end) return '—';
    const durationMs = new Date(end).getTime() - new Date(start).getTime();
    if (durationMs < 0) return '—';
    const seconds = durationMs / 1000;
    if (seconds < 1) return '< 1s';
    if (seconds < 60) return `${seconds.toFixed(0)}s`;
    const minutes = Math.floor(seconds / 60);
    const remainingSeconds = seconds % 60;
    if (minutes < 60) return `${minutes}m ${remainingSeconds.toFixed(0)}s`;
    const hours = Math.floor(minutes / 60);
    const remainingMinutes = minutes % 60;
    return `${hours}h ${remainingMinutes}m ${remainingSeconds.toFixed(0)}s`;
}

export function formatElapsed(start: string | null, end: string | null) {
    if (!start) return '';
    const endDate = end ? new Date(end) : new Date();
    const durationMs = endDate.getTime() - new Date(start).getTime();
    if (durationMs < 0) return '';
    const seconds = Math.floor(durationMs / 1000);
    if (seconds < 60) return `${seconds}s`;
    const minutes = Math.floor(seconds / 60);
    const remainingSeconds = seconds % 60;
    if (minutes < 60) return `${minutes}m ${remainingSeconds}s`;
    const hours = Math.floor(minutes / 60);
    const remainingMinutes = minutes % 60;
    return `${hours}h ${remainingMinutes}m ${remainingSeconds}s`;
}

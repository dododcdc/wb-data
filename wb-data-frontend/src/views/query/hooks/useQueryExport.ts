/**
 * 查询结果异步导出任务与下载管理 hook
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
    cancelQueryExportTask,
    createQueryExportTask,
    getQueryExportTaskDownloadUrl,
    listQueryExportTasks,
    type QueryExportTask,
} from '../../../api/query';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import request from '../../../utils/request';
import { upsertExportTask } from '../exportUtils';
import {
    EXPORT_DOWNLOAD_TIMEOUT_MS,
    EXPORT_TASK_POLL_INTERVAL_MS,
} from '../queryConstants';
import type { ExportState, QueryEditorError } from '../types';

const SMALL_EXPORT_AUTO_DOWNLOAD_LIMIT = 1000;
const DOWNLOAD_ERROR_MESSAGE = '请稍后重试';

async function resolveDownloadErrorMessage(error: unknown) {
    const data = (error as { response?: { data?: unknown } }).response?.data;
    if (!(data instanceof Blob)) return DOWNLOAD_ERROR_MESSAGE;

    const bodyText = (await data.text()).trim();
    if (!bodyText) return DOWNLOAD_ERROR_MESSAGE;

    try {
        const parsed = JSON.parse(bodyText) as { message?: unknown };
        if (typeof parsed.message === 'string' && parsed.message.trim()) {
            return parsed.message.trim();
        }
        return DOWNLOAD_ERROR_MESSAGE;
    } catch {
        return bodyText;
    }
}

export interface UseQueryExportParams {
    canExport?: boolean;
    resultCollapsed: boolean;
    activeResultDataSourceId: string;
    activeResultSql: string;
    activeResultDatabase: string;
    showFeedback: (payload: FeedbackPayload, durationMs?: number) => void;
}

export function useQueryExport({
    canExport = true,
    resultCollapsed,
    activeResultDataSourceId,
    activeResultSql,
    activeResultDatabase,
    showFeedback,
}: UseQueryExportParams) {
    const [showExportMenu, setShowExportMenu] = useState(false);
    const [showExportTasksMenu, setShowExportTasksMenu] = useState(false);
    const [exportState, setExportState] = useState<ExportState>({ status: 'idle' });
    const [exportTasks, setExportTasks] = useState<QueryExportTask[]>([]);
    const [loadingExportTasks, setLoadingExportTasks] = useState(false);
    const [cancellingExportTaskIds, setCancellingExportTaskIds] = useState<Set<string>>(new Set());

    const exportMenuRef = useRef<HTMLDivElement>(null);
    const exportTasksMenuRef = useRef<HTMLDivElement>(null);
    const exportStateTimerRef = useRef<number | null>(null);
    const exportTasksSeqRef = useRef(0);
    const autoDownloadCandidateIdsRef = useRef<Set<string>>(new Set());

    const activeExportTaskCount = useMemo(() => {
        return exportTasks.filter((task) => task.status === 'PENDING' || task.status === 'RUNNING').length;
    }, [exportTasks]);

    const shouldShowExportTasksButton = exportTasks.length > 0 || loadingExportTasks;

    const showExportFeedback = useCallback((nextState: ExportState) => {
        if (exportStateTimerRef.current !== null) {
            window.clearTimeout(exportStateTimerRef.current);
            exportStateTimerRef.current = null;
        }

        setExportState(nextState);

        if (nextState.status === 'error') {
            exportStateTimerRef.current = window.setTimeout(() => {
                setExportState({ status: 'idle' });
                exportStateTimerRef.current = null;
            }, 2800);
        }
    }, []);

    const closeExportMenus = useCallback(() => {
        setShowExportMenu(false);
        setShowExportTasksMenu(false);
    }, []);

    const resetForGroupChange = useCallback(() => {
        exportTasksSeqRef.current += 1;
        autoDownloadCandidateIdsRef.current.clear();
        setExportTasks([]);
        setCancellingExportTaskIds(new Set());
        setShowExportMenu(false);
        setShowExportTasksMenu(false);
        showExportFeedback({ status: 'idle' });
    }, [showExportFeedback]);

    const loadExportTasks = useCallback(async ({ silent = false }: { silent?: boolean } = {}) => {
        if (!canExport) return;
        const seq = ++exportTasksSeqRef.current;
        if (!silent) setLoadingExportTasks(true);

        try {
            const tasks = await listQueryExportTasks();
            if (seq !== exportTasksSeqRef.current) return;
            setExportTasks(tasks);
        } catch {
            if (seq !== exportTasksSeqRef.current) return;
            if (!silent) {
                showExportFeedback({
                    status: 'error',
                    message: '导出任务列表加载失败，请稍后重试。',
                });
            }
        } finally {
            if (!silent && seq === exportTasksSeqRef.current) setLoadingExportTasks(false);
        }
    }, [canExport, showExportFeedback]);

    const createAsyncExportTask = useCallback(async (format: 'csv' | 'xlsx') => {
        if (!activeResultDataSourceId || !activeResultSql) {
            showExportFeedback({ status: 'error', format, message: '请先成功执行查询后再创建导出任务。' });
            return;
        }

        const formatLabel = format === 'csv' ? 'CSV' : 'Excel';
        showExportFeedback({ status: 'exporting', format, message: `正在创建 ${formatLabel} 导出任务...` });
        try {
            const task = await createQueryExportTask(
                Number(activeResultDataSourceId),
                activeResultSql,
                activeResultDatabase || undefined,
                format,
            );
            setExportTasks((currentTasks) => upsertExportTask(currentTasks, task));
            if (task.status === 'PENDING' || task.status === 'RUNNING' || task.status === 'SUCCESS') {
                autoDownloadCandidateIdsRef.current.add(task.taskId);
            }
            setShowExportMenu(false);
            showExportFeedback({ status: 'idle' });
            if (task.status === 'SUCCESS' && (task.exportedRows ?? 0) <= SMALL_EXPORT_AUTO_DOWNLOAD_LIMIT) {
                autoDownloadCandidateIdsRef.current.delete(task.taskId);
                void downloadExportTask(task.taskId, task.fileName);
            }
            if (showExportTasksMenu) {
                void loadExportTasks({ silent: true });
            } else {
                setShowExportTasksMenu(true);
            }
        } catch (error: unknown) {
            const requestError = error as QueryEditorError;
            showExportFeedback({
                status: 'error',
                format,
                message: requestError.response?.data?.message || requestError.message || `${formatLabel} 导出任务创建失败，请重试。`,
            });
        }
    }, [activeResultDataSourceId, activeResultDatabase, activeResultSql, loadExportTasks, showExportFeedback, showExportTasksMenu]); // eslint-disable-line react-hooks/exhaustive-deps

    const downloadExportTask = useCallback(async (taskId: string, preferredFileName?: string | null) => {
        try {
            const blob = await request.get<unknown, Blob>(getQueryExportTaskDownloadUrl(taskId), {
                responseType: 'blob',
                timeout: EXPORT_DOWNLOAD_TIMEOUT_MS,
            });
            const fallbackName = exportTasks.find((t) => t.taskId === taskId)?.fileName;
            const resolvedFileName = preferredFileName?.trim() || fallbackName?.trim() || `query-export-${taskId}.csv`;
            const url = window.URL.createObjectURL(blob);
            const link = document.createElement('a');
            link.href = url;
            link.download = resolvedFileName;
            document.body.appendChild(link);
            link.click();
            document.body.removeChild(link);
            window.setTimeout(() => {
                window.URL.revokeObjectURL(url);
            }, 10_000);
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '下载失败',
                detail: await resolveDownloadErrorMessage(error),
            });
        }
    }, [exportTasks, showFeedback]);

    const cancelExportTask = useCallback(async (taskId: string) => {
        setCancellingExportTaskIds((prev) => new Set(prev).add(taskId));
        try {
            const updatedTask = await cancelQueryExportTask(taskId);
            setExportTasks((currentTasks) => upsertExportTask(currentTasks, updatedTask));
        } catch (error: unknown) {
            const requestError = error as QueryEditorError;
            showFeedback({
                tone: 'error',
                title: '取消导出失败',
                detail: requestError.response?.data?.message || requestError.message || '请稍后重试。',
            });
        } finally {
            setCancellingExportTaskIds((prev) => {
                if (!prev.has(taskId)) return prev;
                const next = new Set(prev);
                next.delete(taskId);
                return next;
            });
        }
    }, [showFeedback]);

    useEffect(() => {
        return () => {
            if (exportStateTimerRef.current !== null) {
                window.clearTimeout(exportStateTimerRef.current);
            }
        };
    }, []);

    useEffect(() => {
        if (!canExport) return;
        void loadExportTasks({ silent: true });
    }, [canExport, loadExportTasks]);

    useEffect(() => {
        if (!canExport || autoDownloadCandidateIdsRef.current.size === 0) return;
        for (const task of exportTasks) {
            if (!autoDownloadCandidateIdsRef.current.has(task.taskId)) continue;
            if (task.status === 'FAILED') {
                autoDownloadCandidateIdsRef.current.delete(task.taskId);
                continue;
            }
            if (task.status === 'SUCCESS') {
                autoDownloadCandidateIdsRef.current.delete(task.taskId);
                if ((task.exportedRows ?? 0) <= SMALL_EXPORT_AUTO_DOWNLOAD_LIMIT) {
                    void downloadExportTask(task.taskId, task.fileName);
                    showFeedback({
                        tone: 'success',
                        title: '导出完成，已开始下载',
                        detail: task.fileName ?? '',
                    });
                }
            }
        }
    }, [canExport, downloadExportTask, exportTasks, showFeedback]);

    useEffect(() => {
        if (!canExport || activeExportTaskCount === 0) return;

        const timer = window.setInterval(() => {
            void loadExportTasks({ silent: true });
        }, EXPORT_TASK_POLL_INTERVAL_MS);

        return () => window.clearInterval(timer);
    }, [activeExportTaskCount, canExport, loadExportTasks]);

    useEffect(() => {
        if (resultCollapsed) {
            setShowExportMenu(false);
            setShowExportTasksMenu(false);
            return;
        }
        if (!showExportMenu && !showExportTasksMenu) return;

        const handleClickOutside = (e: MouseEvent) => {
            const target = e.target as Node;
            const clickedInsideExportMenu = exportMenuRef.current?.contains(target);
            const clickedInsideExportTasksMenu = exportTasksMenuRef.current?.contains(target);
            if (!clickedInsideExportMenu && !clickedInsideExportTasksMenu) {
                setShowExportMenu(false);
                setShowExportTasksMenu(false);
            }
        };

        const handleEscape = (e: KeyboardEvent) => {
            if (e.key === 'Escape') {
                setShowExportMenu(false);
                setShowExportTasksMenu(false);
            }
        };

        document.addEventListener('mousedown', handleClickOutside);
        document.addEventListener('keydown', handleEscape);
        return () => {
            document.removeEventListener('mousedown', handleClickOutside);
            document.removeEventListener('keydown', handleEscape);
        };
    }, [resultCollapsed, showExportMenu, showExportTasksMenu]);

    useEffect(() => {
        if (!canExport || !showExportTasksMenu) return;
        void loadExportTasks();
    }, [canExport, loadExportTasks, showExportTasksMenu]);

    return {
        showExportMenu,
        setShowExportMenu,
        showExportTasksMenu,
        setShowExportTasksMenu,
        exportMenuRef,
        exportTasksMenuRef,
        exportState,
        exportTasks,
        loadingExportTasks,
        activeExportTaskCount,
        shouldShowExportTasksButton,
        cancellingExportTaskIds,
        createAsyncExportTask,
        downloadExportTask,
        cancelExportTask,
        showExportFeedback,
        loadExportTasks,
        closeExportMenus,
        resetForGroupChange,
    };
}

import { useEffect, useState, useCallback, useRef } from 'react';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { Terminal } from 'lucide-react';
import {
    getOfflineExecution,
    getOfflineExecutionLogs,
    type OfflineExecutionDetail,
    type OfflineExecutionLogEntry,
} from '../../../api/offline';
import { useAuthStore } from '../../../utils/auth';
import { getErrorMessage } from '../../../utils/error';
import { useDelayedBusy } from '../../../hooks/useDelayedBusy';
import { isActiveStatus } from '../../../components/execution/executionPresentation';
import ExecutionTopBar from './ExecutionTopBar';
import ExecutionNodeTabs from './ExecutionNodeTabs';
import LogToolbar from './LogToolbar';
import LogViewer, { type LogViewerHandle } from '../../../components/execution/LogViewer';
import { useExecutionLogControls } from '../../../components/execution/useExecutionLogControls';
import './ExecutionDetailPage.css';

export default function ExecutionDetailPage() {
    const navigate = useNavigate();
    const { executionId } = useParams<{ executionId: string }>();
    const [searchParams] = useSearchParams();
    const initialTaskId = searchParams.get('taskId')?.trim() || null;
    const currentGroup = useAuthStore((state) => state.currentGroup);
    const groupId = currentGroup?.id ?? null;

    const [detail, setDetail] = useState<OfflineExecutionDetail | null>(null);
    const [detailLoading, setDetailLoading] = useState(false);
    const [detailError, setDetailError] = useState<string | null>(null);
    const [logs, setLogs] = useState<OfflineExecutionLogEntry[]>([]);
    const [logsLoading, setLogsLoading] = useState(false);
    const [logsError, setLogsError] = useState<string | null>(null);
    const [selectedTaskId, setSelectedTaskId] = useState<string | null>(initialTaskId);
    const logViewerRef = useRef<LogViewerHandle>(null);
    const detailSeqRef = useRef(0);
    const detailInFlightRef = useRef(false);
    const logSeqRef = useRef(0);
    const logInFlightRef = useRef(false);
    const prevLogPollRef = useRef<{ executionId: string | undefined; taskId: string | null; active: boolean }>({
        executionId,
        taskId: initialTaskId,
        active: false,
    });

    const {
        activeLevels,
        searchQuery,
        setSearchQuery,
        isAtBottom,
        setIsAtBottom,
        currentMatchIndex,
        displayedItems,
        matchIndices,
        currentMatchPosition,
        levelCounts,
        handleToggleLevel,
        handleNextMatch,
        handlePrevMatch,
        resetControls,
    } = useExecutionLogControls(logs, logViewerRef);

    // Reset when execution changes
    useEffect(() => {
        setDetail(null);
        setDetailError(null);
        setLogs([]);
        setLogsError(null);
        setSelectedTaskId(initialTaskId);
        resetControls();
    }, [executionId, groupId, initialTaskId, resetControls]);

    const fetchDetail = useCallback(async (silent = false) => {
        if (!groupId || !executionId) return;
        if (silent && detailInFlightRef.current) return;
        const seq = (detailSeqRef.current += 1);
        detailInFlightRef.current = true;
        if (!silent) {
            setDetailLoading(true);
            setDetailError(null);
        }
        try {
            const nextDetail = await getOfflineExecution(groupId, executionId);
            if (seq !== detailSeqRef.current) return;
            setDetail(nextDetail);
            setDetailError(null);
        } catch (error) {
            if (seq !== detailSeqRef.current) return;
            if (!silent) {
                setDetailError(getErrorMessage(error, '暂时无法读取执行详情。'));
            }
        } finally {
            if (seq === detailSeqRef.current) {
                detailInFlightRef.current = false;
                setDetailLoading(false);
            }
        }
    }, [executionId, groupId]);

    useEffect(() => {
        void fetchDetail(false);
        return () => {
            detailSeqRef.current += 1;
            detailInFlightRef.current = false;
        };
    }, [fetchDetail]);

    // Fetch logs (supports null = all logs including orchestration layer)
    const fetchLogs = useCallback(async (taskId: string | null, silent = false, force = false) => {
        if (!groupId || !executionId) return;
        if (silent && !force && logInFlightRef.current) return;
        const seq = (logSeqRef.current += 1);
        logInFlightRef.current = true;
        if (!silent) {
            setLogsLoading(true);
            setLogsError(null);
        }
        try {
            const nextLogs = await getOfflineExecutionLogs(groupId, executionId, taskId ?? undefined);
            if (seq !== logSeqRef.current) return;
            setLogs(nextLogs);
            setLogsError(null);
        } catch (error) {
            if (seq !== logSeqRef.current) return;
            if (!silent) {
                setLogsError(getErrorMessage(error, '暂时无法读取执行日志。'));
            }
        } finally {
            if (seq === logSeqRef.current) {
                logInFlightRef.current = false;
                setLogsLoading(false);
            }
        }
    }, [executionId, groupId]);

    useEffect(() => {
        setLogs([]);
        setLogsError(null);
        void fetchLogs(selectedTaskId);
        return () => {
            logSeqRef.current += 1;
            logInFlightRef.current = false;
        };
    }, [fetchLogs, selectedTaskId]);

    const isDetailActive = Boolean(detail && isActiveStatus(detail.status));

    // Poll execution detail while active
    useEffect(() => {
        if (!isDetailActive) return;
        const timer = setInterval(() => {
            void fetchDetail(true);
        }, 3000);
        return () => clearInterval(timer);
    }, [fetchDetail, isDetailActive]);

    // Auto-refresh logs silently while active and force a terminal fetch on completion
    useEffect(() => {
        const prev = prevLogPollRef.current;
        prevLogPollRef.current = { executionId, taskId: selectedTaskId, active: isDetailActive };

        if (
            prev.executionId === executionId
            && prev.taskId === selectedTaskId
            && prev.active
            && !isDetailActive
        ) {
            void fetchLogs(selectedTaskId, true, true);
            return;
        }

        if (!isDetailActive) return;
        const timer = setInterval(() => {
            void fetchLogs(selectedTaskId, true);
        }, 3000);
        return () => clearInterval(timer);
    }, [executionId, fetchLogs, isDetailActive, selectedTaskId]);

    const handleSelectTask = useCallback((taskId: string | null) => {
        if (taskId === selectedTaskId) return;
        resetControls();
        setSelectedTaskId(taskId);
    }, [resetControls, selectedTaskId]);

    const handleBack = useCallback(() => {
        const flowPath = detail?.flowPath;
        if (flowPath) {
            navigate(`/offline?flowPath=${encodeURIComponent(flowPath)}`);
        } else {
            navigate('/offline');
        }
    }, [navigate, detail?.flowPath]);

    const detailBusy = useDelayedBusy(detailLoading);
    const logsBusy = useDelayedBusy(logsLoading);

    if (!groupId || !executionId) {
        return <div className="log-page-empty">缺少执行上下文，无法读取详情。</div>;
    }

    if (detailBusy) {
        return (
            <div className="log-page" role="status">
                <span className="sr-only">正在读取执行详情</span>
                <div className="log-page-skeleton" aria-hidden="true">
                    <span className="skeleton-line log-page-skeleton-bar" />
                    <span className="skeleton-line log-page-skeleton-tabs" />
                    <div className="log-page-skeleton-logs">
                        {Array.from({ length: 8 }).map((_, i) => (
                            <span key={i} className="skeleton-line log-page-skeleton-log-line" />
                        ))}
                    </div>
                </div>
            </div>
        );
    }

    if (detailLoading) {
        return null;
    }

    if (detailError) {
        return (
            <div className="log-page-empty log-page-error" role="alert">
                <p>{detailError}</p>
                <button type="button" onClick={() => { void fetchDetail(); }}>重试</button>
            </div>
        );
    }

    if (!detail) {
        return <div className="log-page-empty">未找到这条执行记录。</div>;
    }

    return (
        <div className="log-page">
            <ExecutionTopBar
                flowPath={detail.flowPath}
                status={detail.status}
                startDate={detail.startDate ?? detail.createdAt}
                endDate={detail.endDate}
                onBack={handleBack}
            />
            <ExecutionNodeTabs
                taskRuns={detail.taskRuns}
                selectedTaskId={selectedTaskId}
                onSelect={handleSelectTask}
            />
            <LogToolbar
                levelCounts={levelCounts}
                activeLevels={activeLevels}
                onToggleLevel={handleToggleLevel}
                onSearch={setSearchQuery}
                searchQuery={searchQuery}
                onScrollToBottom={() => logViewerRef.current?.scrollToBottom()}
                isAtBottom={isAtBottom}
                matchCount={matchIndices.length}
                currentMatchIndex={currentMatchIndex}
                onNextMatch={handleNextMatch}
                onPrevMatch={handlePrevMatch}
            />
            {logsBusy ? (
                <div className="log-viewer-loading" role="status">
                    <span className="sr-only">正在加载日志</span>
                    <div className="log-viewer-skeleton" aria-hidden="true">
                        {Array.from({ length: 12 }).map((_, i) => (
                            <div key={i} className="log-line-skeleton">
                                <span className="skeleton-block w-16" />
                                <span className="skeleton-block w-10" />
                                <span className="skeleton-block w-full" />
                            </div>
                        ))}
                    </div>
                </div>
            ) : logsError ? (
                <div className="log-viewer-error" role="alert">
                    <p>{logsError}</p>
                    <button type="button" onClick={() => { void fetchLogs(selectedTaskId); }}>重试</button>
                </div>
            ) : logsLoading && logs.length === 0 ? (
                <div className="log-viewer-pending" aria-hidden="true" />
            ) : logs.length === 0 ? (
                <div className="log-page-empty-state">
                    {selectedTaskId !== null ? (
                        <>
                            <strong>当前节点暂无日志</strong>
                            <p>该节点尚未输出日志，或执行在编排阶段提前结束。</p>
                            <button
                                type="button"
                                className="log-page-empty-action"
                                onClick={() => handleSelectTask(null)}
                            >
                                <Terminal size={13} aria-hidden="true" />
                                查看全部日志
                            </button>
                        </>
                    ) : (
                        <>
                            <strong>暂无日志</strong>
                            <p>
                                {isActiveStatus(detail.status)
                                    ? '执行进行中，日志生成后将自动刷新。'
                                    : '本次执行暂无可展示的日志记录。'}
                            </p>
                        </>
                    )}
                </div>
            ) : displayedItems.length === 0 ? (
                <div className="log-page-empty-state">
                    <strong>当前筛选条件下暂无匹配日志</strong>
                    <p>可清空关键词或级别筛选后重新查看。</p>
                    <button
                        type="button"
                        className="log-page-empty-action"
                        onClick={resetControls}
                    >
                        重置筛选
                    </button>
                </div>
            ) : (
                <LogViewer
                    ref={logViewerRef}
                    items={displayedItems}
                    searchQuery={searchQuery}
                    currentMatchPosition={currentMatchPosition}
                    onAtBottomChange={setIsAtBottom}
                    hideTaskColumn={selectedTaskId !== null}
                />
            )}
        </div>
    );
}

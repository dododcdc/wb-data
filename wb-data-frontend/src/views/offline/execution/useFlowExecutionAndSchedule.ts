import { useCallback, useEffect, useMemo, useRef, useState, type MutableRefObject } from 'react';
import { AxiosError } from 'axios';
import type { Edge, Node } from '@xyflow/react';
import { listEnvironments, type RuntimeEnvironment } from '../../../api/environments';
import {
    createOfflineDocumentDebugExecution,
    getOfflineExecution,
    getOfflineSchedule,
    listOfflineExecutions,
    stopAllOfflineExecutions,
    stopOfflineExecution,
    type OfflineExecutionDetail,
    type OfflineExecutionListItem,
    type OfflineFlowDocument,
    type OfflineSchedulePeriod,
    type OfflineScheduleResponse,
} from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import { getErrorMessage } from '../../../utils/error';
import { buildDraftExecutionRequest } from './draftExecution';
import { isSaveConflictError } from '../draft/flowSaveTransaction';
import { isActiveStatus } from '../../../components/execution/executionPresentation';
import { defaultPlannedTimeValue, getExecutionTimeRequirement } from './executionTimeContext';
import { updateFlowScheduleDraft, type FlowDraftSession } from '../draft/flowDraftController';
import {
    buildCronFromPeriodParts,
    DEFAULT_PERIOD_PARTS,
    isValidCronExpression,
    parsePeriodPartsFromCron,
    type SchedulePeriodParts,
} from '../schedule/ScheduleUtils';

interface UseFlowExecutionAndScheduleParams {
    groupId: number | null;
    activeFlowPath: string | null;
    draftSession: FlowDraftSession | null;
    flowDocument: OfflineFlowDocument | null;
    selectedTaskIds: string[];
    nodeEditorOpen: boolean;
    defaultTimezone: string;
    canvasNodesRef: MutableRefObject<Node[]>;
    canvasEdgesRef: MutableRefObject<Edge[]>;
    waitForInFlightSave?: () => Promise<void>;
    hasInFlightSave?: () => boolean;
    getLatestFlowDocument?: () => OfflineFlowDocument | null;
    setDraftSession: (session: FlowDraftSession) => void;
    showFeedback: (payload: FeedbackPayload) => void;
}

export function useFlowExecutionAndSchedule({
    groupId,
    activeFlowPath,
    draftSession,
    flowDocument,
    selectedTaskIds,
    nodeEditorOpen,
    defaultTimezone,
    canvasNodesRef,
    canvasEdgesRef,
    waitForInFlightSave,
    hasInFlightSave,
    getLatestFlowDocument,
    setDraftSession,
    showFeedback,
}: UseFlowExecutionAndScheduleParams) {
    const [executionDialogOpen, setExecutionDialogOpen] = useState(false);
    const [executionContextDialogOpen, setExecutionContextDialogOpenState] = useState(false);
    const [plannedTime, setPlannedTime] = useState('');
    const [parameterOverrides, setParameterOverrides] = useState<Record<string, string>>({});
    const [environments, setEnvironments] = useState<RuntimeEnvironment[]>([]);
    const [executionEnvCode, setExecutionEnvCode] = useState('dev');
    const [executionSubmitting, setExecutionSubmitting] = useState(false);
    const [executions, setExecutions] = useState<OfflineExecutionListItem[]>([]);
    const [executionsLoading, setExecutionsLoading] = useState(false);
    const [executionsError, setExecutionsError] = useState<string | null>(null);
    const [activeExecutionId, setActiveExecutionId] = useState<string | null>(null);
    const [executionDetail, setExecutionDetail] = useState<OfflineExecutionDetail | null>(null);
    const [executionDetailLoading, setExecutionDetailLoading] = useState(false);
    const [executionDetailError, setExecutionDetailError] = useState<string | null>(null);
    const [executionActionPending, setExecutionActionPending] = useState<string | null>(null);
    const [executionRequestedByFilter, setExecutionRequestedByFilter] = useState<number | null>(null);
    const [scheduleDialogOpen, setScheduleDialogOpen] = useState(false);
    const [schedule, setSchedule] = useState<OfflineScheduleResponse | null>(null);
    const [, setScheduleLoading] = useState(false);
    const [scheduleSaving] = useState(false);
    const [scheduleCron, setScheduleCron] = useState('');
    const [schedulePeriod, setSchedulePeriod] = useState<OfflineSchedulePeriod>('DAILY');
    const [scheduleRetryEnabled, setScheduleRetryEnabled] = useState(false);
    const [scheduleRetryCount, setScheduleRetryCount] = useState(3);
    const [scheduleRetryIntervalMinutes, setScheduleRetryIntervalMinutes] = useState(5);
    const scheduleTimezone = draftSession?.workingDraft.runtimeTimezone || defaultTimezone;
    const groupIdRef = useRef(groupId);
    const actionVersionRef = useRef(0);
    const scheduleLoadVersionRef = useRef(0);
    const executionListSeqRef = useRef(0);
    const executionDetailSeqRef = useRef(0);
    const executionDetailInFlightRef = useRef(false);
    const executionSubmittingRef = useRef(false);
    const activeExecutionIdRef = useRef<string | null>(activeExecutionId);
    const executionDialogOpenRef = useRef(executionDialogOpen);
    const skipNextAutoRefreshRef = useRef(false);
    activeExecutionIdRef.current = activeExecutionId;
    executionDialogOpenRef.current = executionDialogOpen;
    const defaultDebugEnvCode = useMemo(
        () => environments.find((env) => !env.isProd && env.isDefaultDebug)?.code
            ?? environments.find((env) => !env.isProd)?.code
            ?? 'dev',
        [environments],
    );

    useEffect(() => {
        let active = true;
        listEnvironments('ACTIVE')
            .then((list) => {
                if (active && Array.isArray(list)) {
                    setEnvironments(list);
                    const nextDefault = list.find((env) => !env.isProd && env.isDefaultDebug)?.code
                        ?? list.find((env) => !env.isProd)?.code
                        ?? 'dev';
                    setExecutionEnvCode(nextDefault);
                }
            })
            .catch(() => {});
        return () => {
            active = false;
        };
    }, []);

    const executionTimeRequirement = useMemo(
        () => flowDocument
            ? getExecutionTimeRequirement(flowDocument)
            : {
                requiresConfiguration: false,
                requiresPlannedTime: false,
                hasConstantParameters: false,
                hasEnvSensitiveParameters: false,
                timezone: null,
                parameterKeys: [],
            },
        [flowDocument],
    );

    useEffect(() => {
        if (groupIdRef.current !== groupId) {
            groupIdRef.current = groupId;
            actionVersionRef.current += 1;
            executionListSeqRef.current += 1;
            executionDetailSeqRef.current += 1;
            executionDetailInFlightRef.current = false;
        }
    }, [groupId]);

    const captureGroupActionGuard = useCallback((expectedGroupId: number | null) => {
        const version = actionVersionRef.current;
        return () => groupIdRef.current === expectedGroupId && actionVersionRef.current === version;
    }, []);

    const setExecutionContextDialogOpen = useCallback((open: boolean) => {
        setExecutionContextDialogOpenState(open);
        if (!open) {
            setPlannedTime('');
            setParameterOverrides({});
            setExecutionEnvCode(defaultDebugEnvCode);
        }
    }, [defaultDebugEnvCode]);

    const resetExecutionAndSchedule = useCallback(() => {
        executionListSeqRef.current += 1;
        executionDetailSeqRef.current += 1;
        executionDetailInFlightRef.current = false;
        activeExecutionIdRef.current = null;
        skipNextAutoRefreshRef.current = false;
        setSchedule(null);
        setScheduleCron('');
        setSchedulePeriod('DAILY');
        setScheduleRetryEnabled(false);
        setScheduleRetryCount(3);
        setScheduleRetryIntervalMinutes(5);
        setScheduleDialogOpen(false);
        setExecutionContextDialogOpen(false);
        setExecutionDialogOpen(false);
        setExecutions([]);
        setExecutionsLoading(false);
        setExecutionsError(null);
        setActiveExecutionId(null);
        setExecutionDetail(null);
        setExecutionDetailLoading(false);
        setExecutionDetailError(null);
    }, [setExecutionContextDialogOpen]);

    const loadExecutionDetail = useCallback(async (executionId: string, silent = false) => {
        if (!groupId) return;
        if (silent && executionDetailInFlightRef.current) return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        const seq = (executionDetailSeqRef.current += 1);
        executionDetailInFlightRef.current = true;
        const isCurrentRequest = () => isCurrentGroupAction() && executionDetailSeqRef.current === seq;
        if (!silent) {
            activeExecutionIdRef.current = executionId;
            setActiveExecutionId(executionId);
            setExecutionDetailLoading(true);
            setExecutionDetailError(null);
        }
        try {
            const detail = await getOfflineExecution(groupId, executionId);
            if (!isCurrentRequest()) return;
            activeExecutionIdRef.current = executionId;
            setActiveExecutionId(executionId);
            setExecutionDetail(detail);
            setExecutionDetailError(null);
            setExecutions((current) => current.map((item) => {
                if (item.executionId !== executionId) {
                    return item;
                }
                let durationMs = item.durationMs;
                if (detail.startDate && detail.endDate) {
                    durationMs = new Date(detail.endDate).getTime() - new Date(detail.startDate).getTime();
                }
                return {
                    ...item,
                    status: detail.status,
                    startDate: detail.startDate,
                    endDate: detail.endDate,
                    durationMs,
                };
            }));
        } catch (error) {
            if (!isCurrentRequest()) return;
            if (!silent) {
                const message = getErrorMessage(error, '暂时无法读取执行详情。');
                activeExecutionIdRef.current = executionId;
                setActiveExecutionId(executionId);
                setExecutionDetail(null);
                setExecutionDetailError(message);
                showFeedback({
                    tone: 'error',
                    title: '执行详情读取失败',
                    detail: getErrorMessage(error, ''),
                });
            }
        } finally {
            if (isCurrentRequest()) {
                executionDetailInFlightRef.current = false;
                setExecutionDetailLoading(false);
            }
        }
    }, [captureGroupActionGuard, groupId, showFeedback]);

    const refreshExecutions = useCallback(async (preferExecutionId?: string | null, requestedByOverride?: number | null) => {
        if (!groupId || !activeFlowPath) return;
        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        const seq = (executionListSeqRef.current += 1);
        const isCurrentListRequest = () => isCurrentGroupAction() && executionListSeqRef.current === seq;
        setExecutionsLoading(true);
        setExecutionsError(null);
        try {
            const nextExecutions = await listOfflineExecutions(
                groupId,
                activeFlowPath,
                requestedByOverride === undefined ? executionRequestedByFilter : requestedByOverride,
            );
            if (!isCurrentListRequest()) return;
            setExecutions(nextExecutions);
            setExecutionsError(null);
            const fallbackId = preferExecutionId && nextExecutions.some((item) => item.executionId === preferExecutionId)
                ? preferExecutionId
                : nextExecutions[0]?.executionId ?? null;
            if (fallbackId) {
                await loadExecutionDetail(fallbackId);
            } else {
                executionDetailSeqRef.current += 1;
                executionDetailInFlightRef.current = false;
                activeExecutionIdRef.current = null;
                setExecutionDetailLoading(false);
                setActiveExecutionId(null);
                setExecutionDetail(null);
                setExecutionDetailError(null);
            }
        } catch (error) {
            if (!isCurrentListRequest()) return;
            setExecutionsError(getErrorMessage(error, '暂时无法读取执行记录。'));
            showFeedback({
                tone: 'error',
                title: '执行记录读取失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            if (isCurrentListRequest()) setExecutionsLoading(false);
        }
    }, [activeFlowPath, captureGroupActionGuard, executionRequestedByFilter, groupId, loadExecutionDetail, showFeedback]);

    const openExecutionDialog = useCallback(() => {
        executionListSeqRef.current += 1;
        executionDetailSeqRef.current += 1;
        executionDetailInFlightRef.current = false;
        activeExecutionIdRef.current = null;
        setExecutions([]);
        setExecutionsError(null);
        setActiveExecutionId(null);
        setExecutionDetail(null);
        setExecutionDetailLoading(false);
        setExecutionDetailError(null);
        setExecutionsLoading(true);
        setExecutionDialogOpen(true);
    }, []);

    useEffect(() => {
        if (!executionDialogOpen || !activeFlowPath) return;
        if (skipNextAutoRefreshRef.current) {
            skipNextAutoRefreshRef.current = false;
            return;
        }
        void refreshExecutions(activeExecutionIdRef.current);
    }, [activeFlowPath, executionDialogOpen, refreshExecutions]);

    const isExecutionDetailActive = Boolean(executionDetail && isActiveStatus(executionDetail.status));

    useEffect(() => {
        let timer: ReturnType<typeof setInterval> | null = null;
        if (executionDialogOpen && activeExecutionId && isExecutionDetailActive) {
            timer = setInterval(() => {
                void loadExecutionDetail(activeExecutionId, true);
            }, 3000);
        }
        return () => {
            if (timer) clearInterval(timer);
        };
    }, [activeExecutionId, executionDialogOpen, isExecutionDetailActive, loadExecutionDetail]);

    const validateExecutionRequest = useCallback(() => {
        if (!groupId || !activeFlowPath || !flowDocument) return;
        if (nodeEditorOpen) {
            showFeedback({
                tone: 'error',
                title: '请先完成或关闭节点编辑',
                detail: '',
            });
            return false;
        }
        if (selectedTaskIds.length === 0) {
            showFeedback({
                tone: 'error',
                title: '请先勾选要调试的节点',
                detail: '',
            });
            return false;
        }
        return true;
    }, [activeFlowPath, flowDocument, groupId, nodeEditorOpen, selectedTaskIds.length, showFeedback]);

    const submitExecution = useCallback(async (
        selectedPlannedTime?: string,
        overrides?: Record<string, string>,
        selectedEnvCode?: string,
    ) => {
        if (!groupId || !activeFlowPath || !flowDocument || executionSubmittingRef.current) return;
        executionSubmittingRef.current = true;
        setExecutionSubmitting(true);
        try {
            if (waitForInFlightSave) {
                await waitForInFlightSave();
            }
            const effectiveOverrides = overrides ?? parameterOverrides;
            const effectiveEnvCode = selectedEnvCode
                ?? (executionTimeRequirement.requiresConfiguration ? executionEnvCode : undefined);
            const buildRequest = (doc: OfflineFlowDocument) => buildDraftExecutionRequest({
                groupId,
                flowPath: activeFlowPath,
                flowDocument: doc,
                canvasNodes: canvasNodesRef.current,
                canvasEdges: canvasEdgesRef.current,
                selectedTaskIds,
                plannedTime: selectedPlannedTime,
                parameterOverrides: effectiveOverrides,
                envCode: effectiveEnvCode,
            });
            const initialDocument = getLatestFlowDocument?.() ?? flowDocument;
            let response;
            try {
                response = await createOfflineDocumentDebugExecution(buildRequest(initialDocument));
            } catch (error) {
                if (!isSaveConflictError(error)) {
                    throw error;
                }
                if (hasInFlightSave?.() && waitForInFlightSave) {
                    await waitForInFlightSave();
                }
                const refreshedDocument = getLatestFlowDocument?.() ?? initialDocument;
                const documentVersionChanged = refreshedDocument.documentHash !== initialDocument.documentHash
                    || refreshedDocument.documentUpdatedAt !== initialDocument.documentUpdatedAt;
                if (!documentVersionChanged) {
                    throw error;
                }
                response = await createOfflineDocumentDebugExecution(buildRequest(refreshedDocument));
            }
            showFeedback({
                tone: 'success',
                title: '调试执行已提交',
                detail: `执行 ID：${response.executionId}`,
            });
            setExecutionContextDialogOpen(false);
            setPlannedTime('');
            setParameterOverrides({});
            setExecutionEnvCode(defaultDebugEnvCode);
            if (!executionDialogOpenRef.current) {
                skipNextAutoRefreshRef.current = true;
            }
            openExecutionDialog();
            await refreshExecutions(response.executionId);
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '调试执行失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            executionSubmittingRef.current = false;
            setExecutionSubmitting(false);
        }
    }, [activeFlowPath, canvasEdgesRef, canvasNodesRef, defaultDebugEnvCode, executionEnvCode, executionTimeRequirement.requiresConfiguration, flowDocument, getLatestFlowDocument, groupId, hasInFlightSave, openExecutionDialog, parameterOverrides, refreshExecutions, selectedTaskIds, setExecutionContextDialogOpen, showFeedback, waitForInFlightSave]);

    const execute = useCallback(async () => {
        if (!validateExecutionRequest()) return;
        if (executionTimeRequirement.requiresConfiguration) {
            setParameterOverrides({});
            setExecutionEnvCode(defaultDebugEnvCode);
            if (executionTimeRequirement.requiresPlannedTime) {
                setPlannedTime(defaultPlannedTimeValue(executionTimeRequirement.timezone));
            }
            setExecutionContextDialogOpen(true);
            return;
        }
        await submitExecution();
    }, [defaultDebugEnvCode, executionTimeRequirement.requiresConfiguration, executionTimeRequirement.requiresPlannedTime, executionTimeRequirement.timezone, setExecutionContextDialogOpen, submitExecution, validateExecutionRequest]);

    const confirmExecution = useCallback(async () => {
        if (!validateExecutionRequest()) return;
        if (executionTimeRequirement.requiresPlannedTime && !plannedTime) {
            showFeedback({
                tone: 'error',
                title: '请选择参考计划时间',
                detail: '',
            });
            return;
        }
        await submitExecution(plannedTime, parameterOverrides, executionEnvCode);
    }, [executionEnvCode, executionTimeRequirement.requiresPlannedTime, parameterOverrides, plannedTime, showFeedback, submitExecution, validateExecutionRequest]);

    const stopExecution = useCallback(async (executionId: string) => {
        if (!groupId || !activeFlowPath) return;
        setExecutionActionPending(executionId);
        try {
            await stopOfflineExecution(groupId, executionId);
            showFeedback({
                tone: 'info',
                title: '已请求停止执行',
                detail: '等待执行状态更新',
            });
            await refreshExecutions(executionId);
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '停止执行失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            setExecutionActionPending(null);
        }
    }, [activeFlowPath, groupId, refreshExecutions, showFeedback]);

    const stopAllExecutions = useCallback(async () => {
        if (!groupId || !activeFlowPath) return;
        setExecutionActionPending('ALL');
        try {
            const stoppedCount = await stopAllOfflineExecutions(groupId, activeFlowPath);
            showFeedback({
                tone: 'info',
                title: stoppedCount > 0 ? `已请求停止 ${stoppedCount} 条执行` : '当前无运行中的执行',
                detail: '',
            });
            await refreshExecutions(activeExecutionId);
        } catch (error) {
            showFeedback({
                tone: 'error',
                title: '停止全部执行失败',
                detail: getErrorMessage(error, ''),
            });
        } finally {
            setExecutionActionPending(null);
        }
    }, [activeExecutionId, activeFlowPath, groupId, refreshExecutions, showFeedback]);

    const loadScheduleSnapshot = useCallback(async (path: string) => {
        if (!groupId) return;

        const loadVersion = scheduleLoadVersionRef.current + 1;
        scheduleLoadVersionRef.current = loadVersion;
        setSchedule(null);
        setScheduleCron('');
        setScheduleRetryEnabled(false);
        setScheduleRetryCount(3);
        setScheduleRetryIntervalMinutes(5);

        const draftSchedule = draftSession?.path === path
            ? draftSession.workingDraft.schedule
            : null;
        if (draftSchedule) {
            const retryEnabled = Boolean(draftSchedule.retryEnabled);
            const retryCount = retryEnabled && draftSchedule.retryCount ? draftSchedule.retryCount : 3;
            const retryIntervalMinutes = retryEnabled && draftSchedule.retryIntervalMinutes
                ? draftSchedule.retryIntervalMinutes
                : 5;
            setScheduleCron(draftSchedule.cron);
            setSchedulePeriod(draftSchedule.period);
            setScheduleRetryEnabled(retryEnabled);
            setScheduleRetryCount(retryCount);
            setScheduleRetryIntervalMinutes(retryIntervalMinutes);
            setSchedule({
                groupId,
                path,
                triggerId: 'schedule',
                cron: draftSchedule.cron,
                timezone: draftSchedule.timezone,
                enabled: draftSchedule.enabled,
                period: draftSchedule.period,
                retryEnabled,
                retryCount: retryEnabled ? retryCount : null,
                retryIntervalMinutes: retryEnabled ? retryIntervalMinutes : null,
                contentHash: '',
                fileUpdatedAt: 0,
            });
            return;
        }

        const isCurrentGroupAction = captureGroupActionGuard(groupId);
        const isCurrentScheduleLoad = () => isCurrentGroupAction() && scheduleLoadVersionRef.current === loadVersion;
        setScheduleLoading(true);
        try {
            const nextSchedule = await getOfflineSchedule(groupId, path);
            if (!isCurrentScheduleLoad()) return;
            const retryEnabled = Boolean(nextSchedule.retryEnabled);
            const retryCount = retryEnabled && nextSchedule.retryCount ? nextSchedule.retryCount : 3;
            const retryIntervalMinutes = retryEnabled && nextSchedule.retryIntervalMinutes
                ? nextSchedule.retryIntervalMinutes
                : 5;
            setSchedule(nextSchedule);
            setScheduleCron(nextSchedule.cron);
            setSchedulePeriod(nextSchedule.period);
            setScheduleRetryEnabled(retryEnabled);
            setScheduleRetryCount(retryCount);
            setScheduleRetryIntervalMinutes(retryIntervalMinutes);
        } catch (error) {
            if (!isCurrentScheduleLoad()) return;
            if (error instanceof AxiosError && error.response?.status === 404) {
                setSchedule(null);
                setScheduleCron('0 2 * * *');
                setSchedulePeriod('DAILY');
                setScheduleRetryEnabled(false);
                setScheduleRetryCount(3);
                setScheduleRetryIntervalMinutes(5);
                return;
            }
            showFeedback({
                tone: 'error',
                title: '调度配置读取失败',
                detail: '',
            });
        } finally {
            if (isCurrentScheduleLoad()) {
                setScheduleLoading(false);
            }
        }
    }, [captureGroupActionGuard, draftSession, groupId, showFeedback]);

    const changeSchedulePeriod = useCallback((period: OfflineSchedulePeriod, parts?: SchedulePeriodParts) => {
        setSchedulePeriod(period);
        if (period === 'CUSTOM') return;
        const base = parts ?? parsePeriodPartsFromCron(scheduleCron) ?? DEFAULT_PERIOD_PARTS;
        setScheduleCron(buildCronFromPeriodParts(period, base));
    }, [scheduleCron]);

    const changeScheduleRetry = useCallback((patch: {
        retryEnabled?: boolean;
        retryCount?: number;
        retryIntervalMinutes?: number;
    }) => {
        if (patch.retryEnabled !== undefined) {
            setScheduleRetryEnabled(patch.retryEnabled);
        }
        if (patch.retryCount !== undefined) {
            setScheduleRetryCount(patch.retryCount);
        }
        if (patch.retryIntervalMinutes !== undefined) {
            setScheduleRetryIntervalMinutes(patch.retryIntervalMinutes);
        }
    }, []);

    const stageSchedule = useCallback(async () => {
        if (!draftSession) return;
        if (!isValidCronExpression(scheduleCron, scheduleTimezone)) {
            showFeedback({
                tone: 'error',
                title: 'Cron 表达式无效，无法暂存',
                detail: '',
            });
            return;
        }
        const nextSession = updateFlowScheduleDraft(draftSession, {
            cron: scheduleCron,
            timezone: scheduleTimezone,
            enabled: schedule?.enabled ?? false,
            period: schedulePeriod,
            retryEnabled: scheduleRetryEnabled,
            retryCount: scheduleRetryEnabled ? scheduleRetryCount : null,
            retryIntervalMinutes: scheduleRetryEnabled ? scheduleRetryIntervalMinutes : null,
        });
        setDraftSession(nextSession);
        setScheduleDialogOpen(false);
        showFeedback({
            tone: 'success',
            title: '调度配置已暂存',
            detail: '自动保存后生效',
        });
    }, [
        draftSession,
        schedule?.enabled,
        scheduleCron,
        schedulePeriod,
        scheduleRetryCount,
        scheduleRetryEnabled,
        scheduleRetryIntervalMinutes,
        scheduleTimezone,
        setDraftSession,
        showFeedback,
    ]);

    const toggleSchedule = useCallback(async (enabled: boolean) => {
        if (!draftSession) return;
        // Block enabling with invalid cron; allow disabling so users can turn schedule off.
        if (enabled && !isValidCronExpression(scheduleCron, scheduleTimezone)) {
            showFeedback({
                tone: 'error',
                title: 'Cron 表达式无效，无法开启调度',
                detail: '',
            });
            return;
        }
        const retryCount = scheduleRetryEnabled ? scheduleRetryCount : null;
        const retryIntervalMinutes = scheduleRetryEnabled ? scheduleRetryIntervalMinutes : null;
        const nextSession = updateFlowScheduleDraft(draftSession, {
            cron: scheduleCron,
            timezone: scheduleTimezone,
            enabled,
            period: schedulePeriod,
            retryEnabled: scheduleRetryEnabled,
            retryCount,
            retryIntervalMinutes,
        });
        setDraftSession(nextSession);
        setSchedule((prev) => prev ? {
            ...prev,
            enabled,
            retryEnabled: scheduleRetryEnabled,
            retryCount,
            retryIntervalMinutes,
        } : {
            groupId: groupId!,
            path: activeFlowPath!,
            triggerId: 'schedule',
            cron: scheduleCron,
            timezone: scheduleTimezone,
            enabled,
            period: schedulePeriod,
            retryEnabled: scheduleRetryEnabled,
            retryCount,
            retryIntervalMinutes,
            contentHash: '',
            fileUpdatedAt: 0,
        });
        showFeedback({
            tone: 'success',
            title: enabled ? '调度开启已暂存' : '调度关闭已暂存',
            detail: '推送远程后生效',
        });
    }, [
        activeFlowPath,
        draftSession,
        groupId,
        scheduleCron,
        schedulePeriod,
        scheduleRetryCount,
        scheduleRetryEnabled,
        scheduleRetryIntervalMinutes,
        scheduleTimezone,
        setDraftSession,
        showFeedback,
    ]);

    return {
        executionDialogOpen,
        setExecutionDialogOpen,
        openExecutionDialog,
        executionContextDialogOpen,
        setExecutionContextDialogOpen,
        executionTimeRequirement,
        plannedTime,
        setPlannedTime,
        parameterOverrides,
        setParameterOverrides,
        environments,
        executionEnvCode,
        setExecutionEnvCode,
        executionSubmitting,
        executions,
        executionsLoading,
        executionsError,
        activeExecutionId,
        executionDetail,
        executionDetailLoading,
        executionDetailError,
        executionActionPending,
        executionRequestedByFilter,
        setExecutionRequestedByFilter,
        scheduleDialogOpen,
        setScheduleDialogOpen,
        schedule,
        scheduleCron,
        setScheduleCron,
        schedulePeriod,
        changeSchedulePeriod,
        scheduleRetryEnabled,
        scheduleRetryCount,
        scheduleRetryIntervalMinutes,
        changeScheduleRetry,
        scheduleTimezone,
        scheduleSaving,
        refreshExecutions,
        loadExecutionDetail,
        execute,
        confirmExecution,
        stopExecution,
        stopAllExecutions,
        loadScheduleSnapshot,
        stageSchedule,
        toggleSchedule,
        resetExecutionAndSchedule,
    };
}

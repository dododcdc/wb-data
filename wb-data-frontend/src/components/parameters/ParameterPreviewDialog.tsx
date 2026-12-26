import { useEffect, useMemo, useState } from 'react';
import { Clock3, LoaderCircle, RefreshCw, Search, Sparkles } from 'lucide-react';

import { listEnvironments, type RuntimeEnvironment } from '../../api/environments';
import {
    getParameterGroup,
    getSystemParameterGroup,
    previewParameterGroup,
    previewSystemParameterGroup,
    type ParameterDefinition,
    type ParameterGroup,
    type ParameterGroupSummary,
    type ParameterPreview,
    type ParameterPreviewValue,
} from '../../api/parameterGroups';
import { DateTimePicker } from '../../components/ui/DateTimePicker';
import { SimpleSelect } from '../../components/SimpleSelect';
import { Button } from '../../components/ui/button';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../components/ui/dialog';
import { getErrorMessage } from '../../utils/error';
import { TIMEZONES } from '@/lib/timezones';
import { ParameterPreviewGrid } from './ParameterPreviewGrid';

interface ParameterPreviewDialogProps {
    open: boolean;
    scope?: 'GROUP' | 'GLOBAL';
    groupId?: number;
    parameterGroup: ParameterGroupSummary | null;
    onOpenChange: (open: boolean) => void;
}

function toLocalInputValue(date: Date) {
    const local = new Date(date.getTime() - date.getTimezoneOffset() * 60_000);
    return local.toISOString().slice(0, 16);
}

function browserTimeZone() {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
}

function timeRequirementsOf(definitions: ParameterDefinition[] | undefined) {
    const items = definitions ?? [];
    return {
        hasTimeParameters: items.some((definition) => definition.valueSource === 'SYSTEM_TIME'),
        requiresPlannedTime: items.some((definition) => (
            definition.valueSource === 'SYSTEM_TIME'
            && (definition.timeBasis ?? 'PLANNED_TIME') === 'PLANNED_TIME'
        )),
        requiresExecutionStartTime: items.some((definition) => (
            definition.valueSource === 'SYSTEM_TIME'
            && definition.timeBasis === 'EXECUTION_START_TIME'
        )),
    };
}

function formatParameterRule(
    def?: ParameterDefinition,
    previewVal?: ParameterPreviewValue,
    envCode = 'prod',
): string {
    const source = def?.valueSource ?? previewVal?.valueSource;
    if (source === 'CONSTANT') {
        const hasEnvOverride = envCode !== 'prod'
            && def?.envValues?.[envCode] != null
            && def.envValues[envCode] !== '';
        const val = hasEnvOverride
            ? def!.envValues![envCode]
            : (def?.constantValue ?? (previewVal?.value !== undefined ? String(previewVal.value) : ''));
        const base = val ? `"${val}"` : '固定常量';
        const fallback = previewVal?.fallbackToProd
            ?? (envCode !== 'prod' && !hasEnvOverride);
        return fallback ? `${base}（未配 ${envCode}，回退生产）` : base;
    }
    const basis = (def?.timeBasis ?? previewVal?.timeBasis) === 'EXECUTION_START_TIME' ? '执行开始时间' : '计划时间';
    const offset = def?.offsetDays ?? 0;
    const offsetStr = offset === 0 ? '' : offset > 0 ? ` + ${offset} 天` : ` - ${Math.abs(offset)} 天`;
    const formatStr = def?.format ? ` (${def.format})` : '';
    return `${basis}${offsetStr}${formatStr}`;
}

export default function ParameterPreviewDialog({
    open,
    scope = 'GROUP',
    groupId,
    parameterGroup,
    onOpenChange,
}: ParameterPreviewDialogProps) {
    const isGlobal = scope === 'GLOBAL' || parameterGroup?.scope === 'GLOBAL';
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const [environments, setEnvironments] = useState<RuntimeEnvironment[]>([]);
    const [envCode, setEnvCode] = useState('prod');
    const [plannedTime, setPlannedTime] = useState('');
    const [executionStartTime, setExecutionStartTime] = useState('');
    const [runtimeTimezone, setRuntimeTimezone] = useState('');
    const [preview, setPreview] = useState<ParameterPreview | null>(null);
    const [detail, setDetail] = useState<ParameterGroup | null>(null);
    const [detailLoading, setDetailLoading] = useState(false);
    const [calculating, setCalculating] = useState(false);
    const [error, setError] = useState('');
    const [keyword, setKeyword] = useState('');

    const timeRequirements = useMemo(
        () => timeRequirementsOf(detail?.definitions),
        [detail?.definitions],
    );

    const timezoneOptions = useMemo(() => {
        const timezones = runtimeTimezone && !TIMEZONES.includes(runtimeTimezone)
            ? [runtimeTimezone, ...TIMEZONES]
            : TIMEZONES;
        return timezones.map((timezone) => ({ value: timezone, label: timezone }));
    }, [runtimeTimezone]);

    const envOptions = useMemo(() => {
        const list = environments.length > 0
            ? environments
            : [
                { code: 'prod', name: '生产环境' },
                { code: 'dev', name: '测试环境' },
            ];
        return list.map((env) => ({ value: env.code, label: `${env.name} (${env.code})` }));
    }, [environments]);

    const runPreviewRequest = async (nextEnvCode = envCode) => {
        if (!parameterGroup) return;
        const payload = {
            plannedTime: timeRequirements.requiresPlannedTime ? plannedTime : null,
            executionStartTime: timeRequirements.requiresExecutionStartTime ? executionStartTime : null,
            runtimeTimezone: runtimeTimezone || browserTimeZone(),
            overrides: {},
            ...(nextEnvCode && nextEnvCode !== 'prod' ? { envCode: nextEnvCode } : {}),
        };
        const res = isGlobal
            ? await previewSystemParameterGroup(parameterGroup.id, payload)
            : await previewParameterGroup(groupId!, parameterGroup.id, payload);
        setPreview(res);
    };

    const calculate = async (nextEnvCode = envCode) => {
        if (!parameterGroup || !detail || !timeRequirements.hasTimeParameters) return;
        if (!runtimeTimezone) {
            setError('请选择任务运行时区');
            return;
        }
        if (timeRequirements.requiresPlannedTime && !plannedTime) {
            setError('请选择计划时间');
            return;
        }
        if (timeRequirements.requiresExecutionStartTime && !executionStartTime) {
            setError('请选择执行开始时间');
            return;
        }

        setCalculating(true);
        setError('');
        try {
            await runPreviewRequest(nextEnvCode);
        } catch (cause) {
            setError(getErrorMessage(cause, '参数预览失败'));
        } finally {
            setCalculating(false);
        }
    };

    useEffect(() => {
        if (!open || !parameterGroup) {
            setPreview(null);
            setDetail(null);
            return;
        }
        setEnvCode('prod');
        setPlannedTime('');
        setExecutionStartTime('');
        setRuntimeTimezone('');
        setPreview(null);
        setDetail(null);
        setCalculating(false);
        setKeyword('');
        setError('');

        let cancelled = false;
        listEnvironments('ACTIVE')
            .then((list) => {
                if (!cancelled && Array.isArray(list)) {
                    setEnvironments(list);
                }
            })
            .catch(() => {
                if (!cancelled) setEnvironments([]);
            });

        setDetailLoading(true);
        const detailPromise = isGlobal
            ? getSystemParameterGroup(parameterGroup.id)
            : getParameterGroup(groupId!, parameterGroup.id);
        detailPromise
            .then(async (res) => {
                if (cancelled) return;
                setDetail(res);
                setDetailLoading(false);
                const requirements = timeRequirementsOf(res.definitions);
                if (!requirements.hasTimeParameters) return;

                const now = toLocalInputValue(new Date());
                const timezone = browserTimeZone();
                const nextPlannedTime = requirements.requiresPlannedTime ? now : '';
                const nextExecutionStartTime = requirements.requiresExecutionStartTime ? now : '';
                setPlannedTime(nextPlannedTime);
                setExecutionStartTime(nextExecutionStartTime);
                setRuntimeTimezone(timezone);
                setCalculating(true);
                setError('');
                try {
                    const payload = {
                        plannedTime: requirements.requiresPlannedTime ? nextPlannedTime : null,
                        executionStartTime: requirements.requiresExecutionStartTime ? nextExecutionStartTime : null,
                        runtimeTimezone: timezone,
                        overrides: {},
                    };
                    const previewResult = isGlobal
                        ? await previewSystemParameterGroup(parameterGroup.id, payload)
                        : await previewParameterGroup(groupId!, parameterGroup.id, payload);
                    if (!cancelled) setPreview(previewResult);
                } catch (cause) {
                    if (!cancelled) setError(getErrorMessage(cause, '参数预览失败'));
                } finally {
                    if (!cancelled) setCalculating(false);
                }
            })
            .catch((cause) => {
                if (!cancelled) setError(getErrorMessage(cause, '参数定义加载失败'));
            })
            .finally(() => {
                if (!cancelled) setDetailLoading(false);
            });

        return () => {
            cancelled = true;
        };
    }, [open, parameterGroup, groupId, isGlobal]);

    const handleEnvChange = (nextEnv: string) => {
        setEnvCode(nextEnv);
        if (timeRequirements.hasTimeParameters && preview) {
            void calculate(nextEnv);
        } else if (preview) {
            void runPreviewRequest(nextEnv).catch(() => {});
        }
    };

    // Build unified parameter list merging definitions and resolved preview values
    const parameterItems = useMemo(() => {
        const previewMap = new Map<string, ParameterPreviewValue>();
        if (preview?.values) {
            for (const val of preview.values) {
                previewMap.set(val.key, val);
            }
        }

        const defs = detail?.definitions || [];
        const seenKeys = new Set<string>();
        const list = defs.map((def) => {
            seenKeys.add(def.key);
            const previewVal = previewMap.get(def.key);
            const resolvedConstant = def.valueSource === 'CONSTANT'
                ? (envCode !== 'prod' && def.envValues?.[envCode] != null && def.envValues[envCode] !== ''
                    ? def.envValues[envCode]
                    : (def.constantValue ?? ''))
                : undefined;
            return {
                key: def.key,
                description: def.description,
                valueSource: def.valueSource,
                timeBasis: def.timeBasis,
                ruleText: formatParameterRule(def, previewVal, envCode),
                value: def.valueSource === 'CONSTANT'
                    ? (previewVal && previewVal.resolvedEnvCode === envCode ? previewVal.value : resolvedConstant)
                    : previewVal?.value,
            };
        });

        // Add any preview values not in definitions (fallback)
        if (preview?.values) {
            for (const val of preview.values) {
                if (!seenKeys.has(val.key)) {
                    list.push({
                        key: val.key,
                        description: null,
                        valueSource: val.valueSource,
                        timeBasis: val.timeBasis,
                        ruleText: formatParameterRule(undefined, val, envCode),
                        value: val.value,
                    });
                }
            }
        }

        return list;
    }, [detail?.definitions, envCode, preview?.values]);

    const filteredItems = useMemo(() => {
        if (!keyword.trim()) return parameterItems;
        const q = keyword.trim().toLowerCase();
        return parameterItems.filter(
            (item) =>
                item.key.toLowerCase().includes(q) ||
                (item.description && item.description.toLowerCase().includes(q)) ||
                (item.value !== undefined && String(item.value).toLowerCase().includes(q)),
        );
    }, [parameterItems, keyword]);

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent ref={setDialogEl} className="parameter-preview-dialog">
                <DialogHeader className="parameter-preview-header">
                    <DialogTitle>参数组预览</DialogTitle>
                    <DialogDescription>
                        {parameterGroup ? `${parameterGroup.name} · v${parameterGroup.version}` : '选择一个参数组'}
                    </DialogDescription>
                </DialogHeader>

                <div className="parameter-preview-dialog-body">
                    <div className="parameter-preview-banner">
                        {preview || !timeRequirements.hasTimeParameters
                            ? <Sparkles size={14} className="text-amber-500 shrink-0" />
                            : <Clock3 size={14} className="text-amber-500 shrink-0" />}
                        <div className="parameter-preview-banner-text">
                            {detailLoading
                                ? <span className="skeleton-line parameter-preview-banner-skeleton" role="status" aria-label="正在加载参数定义" />
                                : !timeRequirements.hasTimeParameters
                                    ? '该参数组仅包含固定值，无需提供时间上下文。'
                                    : calculating
                                    ? '正在按浏览器当前时间与时区计算示例值。'
                                    : preview
                                        ? <>时间参数已按 <code>{runtimeTimezone}</code> 与所选时间计算。</>
                                        : '时间参数尚未计算。请提供任务运行时区和所需时间后再计算。'}
                        </div>
                    </div>

                    {timeRequirements.hasTimeParameters ? (
                        <div className="parameter-preview-context-card">
                            <div className="parameter-preview-context-title">
                                <Clock3 size={14} className="text-muted-foreground" />
                                <span>预览时间上下文</span>
                            </div>
                            <div className="parameter-preview-controls">
                                {timeRequirements.requiresPlannedTime ? (
                                    <div className="parameter-preview-field">
                                        <span>计划时间 <b>*</b></span>
                                        <DateTimePicker
                                            ariaLabel="计划时间"
                                            placeholder=""
                                            value={plannedTime}
                                            timezone={runtimeTimezone || null}
                                            onChange={setPlannedTime}
                                        />
                                    </div>
                                ) : null}
                                {timeRequirements.requiresExecutionStartTime ? (
                                    <div className="parameter-preview-field">
                                        <span>执行开始时间 <b>*</b></span>
                                        <DateTimePicker
                                            ariaLabel="执行开始时间"
                                            placeholder=""
                                            value={executionStartTime}
                                            timezone={runtimeTimezone || null}
                                            onChange={setExecutionStartTime}
                                        />
                                    </div>
                                ) : null}
                                <div className="parameter-preview-field">
                                    <span>任务运行时区 <b>*</b></span>
                                    <SimpleSelect
                                        ariaLabel="任务运行时区"
                                        value={runtimeTimezone}
                                        placeholder=""
                                        className="parameter-select"
                                        options={timezoneOptions}
                                        menuContainer={dialogEl}
                                        onChange={setRuntimeTimezone}
                                    />
                                </div>
                                <div className="parameter-preview-calc-action">
                                    <Button
                                        type="button"
                                        variant="outline"
                                        aria-label="计算预览"
                                        className="parameter-preview-calc-btn"
                                        disabled={calculating || detailLoading}
                                        onClick={() => void calculate()}
                                    >
                                        {calculating ? <LoaderCircle size={14} className="animate-spin" /> : <RefreshCw size={14} />}
                                        <span>{preview ? '重新计算' : '计算预览'}</span>
                                    </Button>
                                </div>
                            </div>
                        </div>
                    ) : null}

                    {/* Result Filter & Table */}
                    <div className="parameter-preview-result-container">
                        <div className="parameter-preview-toolbar">
                            <div className="parameter-preview-search">
                                <Search size={13} className="text-muted-foreground" />
                                <input
                                    type="text"
                                    placeholder="搜索参数名、描述或示例值..."
                                    value={keyword}
                                    onChange={(e) => setKeyword(e.target.value)}
                                />
                            </div>
                            <SimpleSelect
                                size="sm"
                                ariaLabel="预览环境"
                                value={envCode}
                                className="parameter-preview-env-select"
                                options={envOptions}
                                menuContainer={dialogEl}
                                onChange={handleEnvChange}
                            />
                            <div className="parameter-preview-count">
                                共 {parameterItems.length} 个参数
                                {keyword.trim() && `（匹配 ${filteredItems.length} 个）`}
                            </div>
                        </div>

                        <div className="parameter-preview-table-wrap">
                            {detailLoading && parameterItems.length === 0 ? (
                                <div className="parameter-preview-loading-cell">
                                    <LoaderCircle size={20} className="animate-spin text-muted-foreground" />
                                    <span>正在推演参数值…</span>
                                </div>
                            ) : filteredItems.length === 0 ? (
                                <div className="parameter-preview-empty-row">
                                    {keyword.trim() ? '未找到匹配的参数' : '该参数组暂无参数定义'}
                                </div>
                            ) : (
                                <ParameterPreviewGrid items={filteredItems} />
                            )}
                        </div>
                    </div>

                    {error ? <p className="parameter-form-error" role="alert">{error}</p> : null}
                </div>

                <DialogFooter className="parameter-preview-footer">
                    <Button type="button" variant="default" onClick={() => onOpenChange(false)}>
                        关闭
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}

import { useEffect, useMemo, useState } from 'react';
import { AlertTriangle, ChevronDown, ChevronRight, LoaderCircle, SlidersHorizontal } from 'lucide-react';
import type { RuntimeEnvironment } from '../../../api/environments';
import type { FlowParameterDefinitionSnapshot } from '../../../api/offline';
import { SimpleSelect } from '../../../components/SimpleSelect';
import { Button } from '../../../components/ui/button';
import { DateTimePicker } from '../../../components/ui/DateTimePicker';
import {
    Dialog,
    DialogBody,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from '../../../components/ui/dialog';
import { Input } from '../../../components/ui/input';

interface ExecutionTimeContextDialogProps {
    open: boolean;
    timezone: string | null;
    parameterKeys: string[];
    definitions?: FlowParameterDefinitionSnapshot[];
    plannedTime: string;
    parameterOverrides?: Record<string, string>;
    envCode?: string;
    environments?: RuntimeEnvironment[];
    pending: boolean;
    onOpenChange: (open: boolean) => void;
    onPlannedTimeChange: (value: string) => void;
    onParameterOverridesChange?: (overrides: Record<string, string>) => void;
    onEnvCodeChange?: (envCode: string) => void;
    onConfirm: () => void;
}

export function ExecutionTimeContextDialog({
    open,
    timezone,
    parameterKeys,
    definitions = [],
    plannedTime,
    parameterOverrides = {},
    envCode = 'dev',
    environments,
    pending,
    onOpenChange,
    onPlannedTimeChange,
    onParameterOverridesChange,
    onEnvCodeChange,
    onConfirm,
}: ExecutionTimeContextDialogProps) {
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);
    const [overridesExpanded, setOverridesExpanded] = useState(false);
    const [warningConfirmed, setWarningConfirmed] = useState(false);
    const requiresPlannedTime = parameterKeys.length > 0;
    const hasDefinitions = definitions.length > 0;
    const constantDefinitions = useMemo(
        () => definitions.filter((definition) => definition.valueSource === 'CONSTANT'),
        [definitions],
    );
    const hasConstantParameters = constantDefinitions.length > 0;
    const hasEnvSensitiveParameters = useMemo(
        () => constantDefinitions.some(
            (definition) => definition.envValues != null && Object.keys(definition.envValues).length > 0,
        ),
        [constantDefinitions],
    );
    const showEnvSelector = Boolean(onEnvCodeChange && hasConstantParameters);
    const envOptions = useMemo(() => {
        const list = environments && environments.length > 0
            ? environments
            : [
                { code: 'dev', name: '测试环境' },
                { code: 'prod', name: '生产环境' },
            ];
        return list.map((env) => ({ value: env.code, label: `${env.name} (${env.code})` }));
    }, [environments]);

    const fallbackKeys = useMemo(() => {
        if (!hasEnvSensitiveParameters || envCode === 'prod') return [];
        return constantDefinitions
            .filter((def) => {
                if (def.key in parameterOverrides) return false;
                const envVal = def.envValues?.[envCode];
                return envVal == null || envVal === '';
            })
            .map((def) => def.key);
    }, [constantDefinitions, envCode, hasEnvSensitiveParameters, parameterOverrides]);

    const isProdSelected = showEnvSelector && envCode === 'prod';
    const hasFallbackWarning = showEnvSelector && envCode !== 'prod' && fallbackKeys.length > 0;
    const requiresRiskConfirmation = isProdSelected || hasFallbackWarning;

    const overridesSignature = JSON.stringify(parameterOverrides);
    useEffect(() => {
        setWarningConfirmed(false);
    }, [open, envCode, overridesSignature]);

    const handleOverrideChange = (key: string, value: string) => {
        if (!onParameterOverridesChange) return;
        onParameterOverridesChange({ ...parameterOverrides, [key]: value });
    };

    const handleOverrideEnabled = (key: string, enabled: boolean) => {
        if (!onParameterOverridesChange) return;
        const next = { ...parameterOverrides };
        if (enabled) next[key] = '';
        else delete next[key];
        onParameterOverridesChange(next);
    };

    const handleClearOverrides = () => {
        if (onParameterOverridesChange) {
            onParameterOverridesChange({});
        }
    };

    const overrideCount = Object.keys(parameterOverrides).length;

    return (
        <Dialog open={open} onOpenChange={onOpenChange}>
            <DialogContent ref={setDialogEl} style={{ maxWidth: '540px' }}>
                <DialogHeader>
                    <DialogTitle>{requiresPlannedTime ? '选择参考计划时间' : '执行参数设置'}</DialogTitle>
                    <DialogDescription>
                        {requiresPlannedTime
                            ? `当前任务定义了 ${parameterKeys.join('、')} 等计划时间参数。请选择这次执行要模拟的计划时间。`
                            : '本次调试执行将使用当前任务绑定的参数。您也可以临时提供覆盖值。'}
                    </DialogDescription>
                </DialogHeader>

                <DialogBody className="space-y-4">
                    {showEnvSelector ? (
                        <div>
                            <label className="mb-1.5 block text-sm font-medium">
                                运行环境
                            </label>
                            <SimpleSelect
                                ariaLabel="调试运行环境"
                                value={envCode}
                                disabled={pending}
                                options={envOptions}
                                menuContainer={dialogEl}
                                onChange={(value) => onEnvCodeChange?.(value)}
                            />
                        </div>
                    ) : null}

                    {requiresRiskConfirmation ? (
                        <div className="rounded-md border border-amber-500/40 bg-amber-500/10 p-3 space-y-2 text-xs text-amber-800 dark:text-amber-300" role="alert">
                            <div className="flex items-start gap-2">
                                <AlertTriangle size={15} className="mt-0.5 shrink-0" aria-hidden="true" />
                                <span>
                                    {isProdSelected
                                        ? '当前选择了生产环境（prod），调试将直接使用生产参数值，请注意数据写入与影响范围。'
                                        : `参数 ${fallbackKeys.join('、')} 未配置 ${envCode} 环境值，将回退使用生产值。请确认或下方覆盖后再执行。`}
                                </span>
                            </div>
                            <label className="flex items-center gap-2 font-medium cursor-pointer select-none">
                                <input
                                    type="checkbox"
                                    checked={warningConfirmed}
                                    disabled={pending}
                                    className="size-4 accent-amber-600"
                                    onChange={(e) => setWarningConfirmed(e.target.checked)}
                                />
                                <span>
                                    {isProdSelected
                                        ? '我已知晓风险，确认使用生产环境参数调试'
                                        : '我已知晓上述参数将回退生产值，继续调试'}
                                </span>
                            </label>
                        </div>
                    ) : null}

                    {requiresPlannedTime ? (
                        <div>
                            <label className="mb-1.5 block text-sm font-medium">
                                计划执行时间 <span className="text-destructive">*</span>
                            </label>
                            <DateTimePicker
                                value={plannedTime}
                                timezone={timezone ?? 'Asia/Shanghai'}
                                disabled={pending}
                                placeholder=""
                                onChange={onPlannedTimeChange}
                            />
                            <p className="mt-1.5 text-xs text-muted-foreground">
                                按任务运行时区 {timezone ?? 'Asia/Shanghai'} 解释；执行开始时间会在 Kestra 真正开始本次执行时自动记录。
                            </p>
                        </div>
                    ) : null}

                    {hasDefinitions ? (
                        <div className="rounded-md border p-3 bg-muted/20">
                            <div className="flex items-center justify-between">
                                <button
                                    type="button"
                                    className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground hover:text-foreground transition-colors"
                                    onClick={() => setOverridesExpanded((prev) => !prev)}
                                >
                                    {overridesExpanded ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                                    <SlidersHorizontal size={13} />
                                    <span>参数临时覆盖</span>
                                    {overrideCount > 0 ? (
                                        <span className="ml-1 rounded-full bg-primary/10 text-primary px-1.5 py-0.2 text-[10px]">
                                            已覆盖 {overrideCount} 项
                                        </span>
                                    ) : null}
                                </button>
                                {overrideCount > 0 ? (
                                    <button
                                        type="button"
                                        className="text-xs text-primary hover:underline"
                                        onClick={handleClearOverrides}
                                    >
                                        重置全部
                                    </button>
                                ) : null}
                            </div>

                            {overridesExpanded ? (
                                <div className="mt-3 space-y-2.5 max-h-48 overflow-y-auto pr-1">
                                    {definitions.map((def) => {
                                        const isOverridden = def.key in parameterOverrides;
                                        const effectiveConstantValue = def.valueSource === 'CONSTANT'
                                            ? (envCode !== 'prod' && def.envValues?.[envCode] != null && def.envValues[envCode] !== ''
                                                ? def.envValues[envCode]
                                                : (def.constantValue ?? '""'))
                                            : null;
                                        const isEnvFallback = def.valueSource === 'CONSTANT'
                                            && hasEnvSensitiveParameters
                                            && envCode !== 'prod'
                                            && !(def.envValues?.[envCode]);
                                        const desc = def.valueSource === 'CONSTANT'
                                            ? `生效值 (${envCode}): ${effectiveConstantValue}${isEnvFallback ? ' · 回退生产' : ''}`
                                            : `时间 (${def.timeBasis === 'EXECUTION_START_TIME' ? '执行开始时间' : '计划时间'})`;

                                        return (
                                            <div key={def.key} className="flex items-center gap-2 text-xs">
                                                <input
                                                    type="checkbox"
                                                    aria-label={`覆盖参数 ${def.key}`}
                                                    checked={isOverridden}
                                                    disabled={pending}
                                                    className="size-4 shrink-0 accent-primary"
                                                    onChange={(event) => handleOverrideEnabled(def.key, event.target.checked)}
                                                />
                                                <div className="w-28 shrink-0 truncate" title={def.key}>
                                                    <code className="font-semibold">{def.key}</code>
                                                </div>
                                                <div className="flex-1">
                                                    <Input
                                                        size={1}
                                                        aria-label={`参数 ${def.key} 覆盖值`}
                                                        className={`h-7 text-xs ${isOverridden ? 'border-primary bg-primary/5' : ''}`}
                                                        placeholder={desc}
                                                        value={parameterOverrides[def.key] ?? ''}
                                                        onChange={(e) => handleOverrideChange(def.key, e.target.value)}
                                                        disabled={pending || !isOverridden}
                                                    />
                                                </div>
                                            </div>
                                        );
                                    })}
                                    <p className="text-[11px] text-muted-foreground">
                                        临时覆盖仅对本次调试有效，不修改参数组定义。
                                    </p>
                                </div>
                            ) : null}
                        </div>
                    ) : null}
                </DialogBody>

                <DialogFooter>
                    <Button variant="outline" onClick={() => onOpenChange(false)} disabled={pending}>
                        取消
                    </Button>
                    <Button
                        onClick={onConfirm}
                        disabled={pending || (requiresPlannedTime && !plannedTime) || (requiresRiskConfirmation && !warningConfirmed)}
                    >
                        {pending ? <LoaderCircle className="animate-spin" /> : null}
                        开始执行
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}

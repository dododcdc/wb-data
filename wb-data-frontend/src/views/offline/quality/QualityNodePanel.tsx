import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
    AlertTriangle,
    Bell,
    Check,
    CheckCircle2,
    Code2,
    Database,
    LoaderCircle,
    Play,
    Plus,
    ShieldAlert,
    ShieldCheck,
    Trash2,
    X,
} from 'lucide-react';

import { listAlertChannels, getAlertChannelTypeLabel } from '../../../api/alert';
import type { FlowParameterDefinitionSnapshot } from '../../../api/offline';
import { getMetadataColumns, getMetadataDatabases, getMetadataTables } from '../../../api/query';
import {
    createRuleFromTemplate,
    parseQualityConfig,
    serializeQualityConfig,
    testRunQualityCheck,
    type QualityCheckRunResponse,
    type QualityNodeConfig,
    type QualityOperator,
    type QualityRuleConfig,
    type QualityRuleType,
    type QualitySeverity,
} from '../../../api/quality';
import { SimpleSelect } from '../../../components/SimpleSelect';
import { Button } from '../../../components/ui/button';
import { getErrorMessage } from '../../../utils/error';
import { QualityResultsTable } from '../../../components/quality/QualityResultsTable';
import './QualityNodePanel.css';

interface QualityNodePanelProps {
    groupId: number | null;
    dataSourceId?: number;
    dataSourceType?: string;
    content: string;
    readOnly?: boolean;
    parameterDefinitions?: FlowParameterDefinitionSnapshot[];
    runtimeTimezone?: string;
    menuContainer?: HTMLElement | null;
    onContentChange: (nextJson: string) => void;
}

const RULE_TYPE_LABELS: Record<QualityRuleType, string> = {
    ROW_COUNT: '行数检查',
    UNIQUE_CHECK: '唯一性',
    NULL_COUNT: '空值行数',
    NULL_RATE: '空值率',
    VALUE_RANGE: '数值范围',
    CUSTOM_SQL: '自定义 SQL',
};

const OPERATOR_OPTIONS: Array<{ value: QualityOperator; label: string }> = [
    { value: 'GT', label: '大于 (>)' },
    { value: 'GTE', label: '大于等于 (>=)' },
    { value: 'EQ', label: '等于 (=)' },
    { value: 'NE', label: '不等于 (!=)' },
    { value: 'LT', label: '小于 (<)' },
    { value: 'LTE', label: '小于等于 (<=)' },
    { value: 'BETWEEN', label: '介于区间' },
];

const PARAM_REGEX = /\^\[([A-Za-z_][A-Za-z0-9_.-]*)\]|\$\{([A-Za-z_][A-Za-z0-9_.-]*)\}/g;

function extractReferencedParams(config: QualityNodeConfig): string[] {
    const set = new Set<string>();
    const scan = (text: string) => {
        if (!text) return;
        for (const match of text.matchAll(PARAM_REGEX)) {
            const key = match[1] || match[2];
            if (key) set.add(key);
        }
    };
    scan(config.whereClause);
    config.rules.forEach((r) => {
        if (r.enabled) scan(r.customSql);
    });
    return Array.from(set);
}

function formatSystemTimeDefault(
    format: string | null | undefined,
    offsetDays: number,
    runtimeTimezone?: string,
): string {
    const target = new Date(Date.now() + (Number.isFinite(offsetDays) ? offsetDays : 0) * 86_400_000);
    const timeZone = runtimeTimezone?.trim() || 'Asia/Shanghai';
    let partsMap: Record<string, string> = {};
    try {
        const formatter = new Intl.DateTimeFormat('en-CA', {
            timeZone,
            year: 'numeric',
            month: '2-digit',
            day: '2-digit',
            hour: '2-digit',
            minute: '2-digit',
            second: '2-digit',
            hour12: false,
        });
        for (const part of formatter.formatToParts(target)) {
            if (part.type !== 'literal') {
                partsMap[part.type] = part.value;
            }
        }
    } catch {
        const pad = (n: number) => String(n).padStart(2, '0');
        partsMap = {
            year: String(target.getUTCFullYear()),
            month: pad(target.getUTCMonth() + 1),
            day: pad(target.getUTCDate()),
            hour: pad(target.getUTCHours()),
            minute: pad(target.getUTCMinutes()),
            second: pad(target.getUTCSeconds()),
        };
    }
    const tokens: Record<string, string> = {
        yyyy: partsMap.year ?? '1970',
        MM: partsMap.month ?? '01',
        dd: partsMap.day ?? '01',
        HH: partsMap.hour === '24' ? '00' : (partsMap.hour ?? '00'),
        mm: partsMap.minute ?? '00',
        ss: partsMap.second ?? '00',
    };
    const pattern = (format ?? '').trim() || 'yyyy-MM-dd';
    return pattern.replace(/yyyy|MM|dd|HH|mm|ss/g, (token) => tokens[token] ?? token);
}

function resolveDefaultDebugParamValue(
    def: FlowParameterDefinitionSnapshot | undefined,
    runtimeTimezone?: string,
): string {
    if (!def) return '';
    if (def.valueSource === 'CONSTANT') {
        const direct = def.constantValue?.trim();
        if (direct) return direct;
        if (def.envValues) {
            const devVal = def.envValues.dev?.trim();
            if (devVal) return devVal;
            for (const val of Object.values(def.envValues)) {
                if (val && val.trim()) return val.trim();
            }
        }
        return '';
    }
    if (def.valueSource === 'SYSTEM_TIME') {
        return formatSystemTimeDefault(def.format, def.offsetDays, runtimeTimezone);
    }
    return '';
}

function parseNullableNumber(raw: string): number | null {
    const trimmed = raw.trim();
    if (!trimmed) return null;
    const num = Number(trimmed);
    return Number.isFinite(num) ? num : null;
}

export function QualityNodePanel({
    groupId,
    dataSourceId,
    content,
    readOnly = false,
    parameterDefinitions = [],
    runtimeTimezone,
    menuContainer = null,
    onContentChange,
}: QualityNodePanelProps) {
    const [config, setConfig] = useState<QualityNodeConfig>(() => parseQualityConfig(content));
    const [timeoutInput, setTimeoutInput] = useState<string>(() => String(parseQualityConfig(content).timeoutSeconds));
    const lastEmittedRef = useRef<string>(content);
    const prevDataSourceIdRef = useRef<number | undefined>(dataSourceId);
    const ruleSeqRef = useRef(10);
    const whereInputRef = useRef<HTMLInputElement | null>(null);
    const touchedParamsRef = useRef<Set<string>>(new Set());

    const [manualTableMode, setManualTableMode] = useState(false);
    const [columnDrafts, setColumnDrafts] = useState<Record<string, string>>({});
    const [testParams, setTestParams] = useState<Record<string, string>>({});
    const [testing, setTesting] = useState(false);
    const [testError, setTestError] = useState('');
    const [testResult, setTestResult] = useState<QualityCheckRunResponse | null>(null);

    // Sync external content changes (e.g. switching node or rollback)
    useEffect(() => {
        if (content === lastEmittedRef.current) return;
        lastEmittedRef.current = content;
        const parsed = parseQualityConfig(content);
        setConfig(parsed);
        setTimeoutInput(String(parsed.timeoutSeconds));
        touchedParamsRef.current.clear();
        setTestParams({});
        setTestResult(null);
        setTestError('');
    }, [content]);

    const commitConfig = useCallback((updater: (prev: QualityNodeConfig) => QualityNodeConfig) => {
        setConfig((prev) => {
            const next = updater(prev);
            const serialized = serializeQualityConfig(next);
            lastEmittedRef.current = serialized;
            onContentChange(serialized);
            return next;
        });
    }, [onContentChange]);

    // When user switches target datasource in the toolbar, reset stale database/table and debug output
    useEffect(() => {
        if (prevDataSourceIdRef.current === dataSourceId) return;
        const prevDs = prevDataSourceIdRef.current;
        prevDataSourceIdRef.current = dataSourceId;
        if (prevDs !== undefined && dataSourceId !== prevDs) {
            setTestResult(null);
            setTestError('');
            commitConfig((prev) => ({
                ...prev,
                database: '',
                table: '',
            }));
        }
    }, [dataSourceId, commitConfig]);

    // Metadata queries for Database -> Table -> Columns
    const databasesQuery = useQuery({
        queryKey: ['quality-metadata-dbs', dataSourceId],
        queryFn: () => getMetadataDatabases(dataSourceId!),
        enabled: dataSourceId != null,
        staleTime: 60_000,
    });

    const tablesQuery = useQuery({
        queryKey: ['quality-metadata-tables', dataSourceId, config.database],
        queryFn: () => getMetadataTables(dataSourceId!, config.database, undefined, 1, 200),
        enabled: dataSourceId != null && Boolean(config.database.trim()),
        staleTime: 60_000,
    });

    const columnsQuery = useQuery({
        queryKey: ['quality-metadata-cols', dataSourceId, config.database, config.table],
        queryFn: () => getMetadataColumns(dataSourceId!, config.database, config.table),
        enabled: dataSourceId != null && Boolean(config.database.trim()) && Boolean(config.table.trim()),
        staleTime: 60_000,
    });

    const channelsQuery = useQuery({
        queryKey: ['quality-alert-channels', groupId],
        queryFn: () => listAlertChannels(groupId!),
        enabled: groupId != null,
        staleTime: 30_000,
    });

    const databases = useMemo(() => databasesQuery.data ?? [], [databasesQuery.data]);
    const tables = useMemo(() => (tablesQuery.data?.data ?? []).map((t) => t.name), [tablesQuery.data]);
    const tableColumns = useMemo(() => columnsQuery.data ?? [], [columnsQuery.data]);
    const enabledChannels = useMemo(
        () => (channelsQuery.data ?? []).filter((ch) => ch.enabled),
        [channelsQuery.data],
    );

    const databaseOptions = useMemo(() => {
        const list = new Set(databases);
        if (config.database.trim()) list.add(config.database.trim());
        return Array.from(list).map((db) => ({ value: db, label: db }));
    }, [databases, config.database]);

    const tableOptions = useMemo(() => {
        const list = new Set(tables);
        if (config.table.trim()) list.add(config.table.trim());
        return Array.from(list).map((t) => ({ value: t, label: t }));
    }, [tables, config.table]);

    const columnOptions = useMemo(
        () => tableColumns.map((col) => ({
            value: col.name,
            label: `${col.name}${col.type ? ` (${col.type})` : ''}`,
        })),
        [tableColumns],
    );

    const hasAnyNonCustomRule = useMemo(
        () => config.rules.some((r) => r.enabled && r.type !== 'CUSTOM_SQL'),
        [config.rules],
    );

    const hasEnabledWarnRule = useMemo(
        () => config.rules.some((r) => r.enabled && r.severity === 'WARN'),
        [config.rules],
    );

    const blockRuleCount = useMemo(
        () => config.rules.filter((r) => r.enabled && r.severity === 'BLOCK').length,
        [config.rules],
    );
    const warnRuleCount = useMemo(
        () => config.rules.filter((r) => r.enabled && r.severity === 'WARN').length,
        [config.rules],
    );

    const referencedParams = useMemo(() => extractReferencedParams(config), [config]);

    const paramDefinitionMap = useMemo(() => {
        const map = new Map<string, FlowParameterDefinitionSnapshot>();
        for (const def of parameterDefinitions) {
            if (def.key) map.set(def.key, def);
        }
        return map;
    }, [parameterDefinitions]);

    // Auto-prefill debug parameter values from bound flow parameter definitions
    useEffect(() => {
        if (referencedParams.length === 0 || paramDefinitionMap.size === 0) return;
        setTestParams((prev) => {
            let changed = false;
            const next = { ...prev };
            for (const key of referencedParams) {
                if (touchedParamsRef.current.has(key)) continue;
                if (next[key] != null && next[key].trim() !== '') continue;
                const fallback = resolveDefaultDebugParamValue(paramDefinitionMap.get(key), runtimeTimezone);
                if (fallback) {
                    next[key] = fallback;
                    changed = true;
                }
            }
            return changed ? next : prev;
        });
    }, [referencedParams, paramDefinitionMap, runtimeTimezone]);

    const handleInsertWhereParam = useCallback((key: string) => {
        if (readOnly) return;
        const token = `^[${key}]`;
        const input = whereInputRef.current;
        const currentValue = config.whereClause;
        if (!currentValue.trim()) {
            const nextValue = `dt = ${token}`;
            commitConfig((prev) => ({ ...prev, whereClause: nextValue }));
            requestAnimationFrame(() => {
                input?.focus();
                input?.setSelectionRange(nextValue.length, nextValue.length);
            });
            return;
        }
        const start = input?.selectionStart ?? currentValue.length;
        const end = input?.selectionEnd ?? start;
        const nextValue = `${currentValue.slice(0, start)}${token}${currentValue.slice(end)}`;
        const nextCaret = start + token.length;
        commitConfig((prev) => ({ ...prev, whereClause: nextValue }));
        requestAnimationFrame(() => {
            input?.focus();
            input?.setSelectionRange(nextCaret, nextCaret);
        });
    }, [commitConfig, config.whereClause, readOnly]);

    const handleAddRule = (type: QualityRuleType) => {
        if (readOnly) return;
        const nextRule = createRuleFromTemplate(type, ruleSeqRef.current++);
        commitConfig((prev) => ({
            ...prev,
            rules: [...prev.rules, nextRule],
        }));
    };

    const handleUpdateRule = (ruleId: string, patch: Partial<QualityRuleConfig>) => {
        if (readOnly) return;
        commitConfig((prev) => ({
            ...prev,
            rules: prev.rules.map((r) => (r.id === ruleId ? { ...r, ...patch } : r)),
        }));
    };

    const handleDeleteRule = (ruleId: string) => {
        if (readOnly) return;
        commitConfig((prev) => ({
            ...prev,
            rules: prev.rules.filter((r) => r.id !== ruleId),
        }));
    };

    const handleToggleColumn = (rule: QualityRuleConfig, colName: string) => {
        if (readOnly) return;
        const exists = rule.columns.includes(colName);
        const nextCols = exists
            ? rule.columns.filter((c) => c !== colName)
            : [...rule.columns, colName];
        handleUpdateRule(rule.id, { columns: nextCols });
    };

    const handleAddCustomColumn = (rule: QualityRuleConfig) => {
        if (readOnly) return;
        const col = (columnDrafts[rule.id] ?? '').trim();
        if (!col) return;
        if (!rule.columns.includes(col)) {
            handleUpdateRule(rule.id, { columns: [...rule.columns, col] });
        }
        setColumnDrafts((prev) => ({ ...prev, [rule.id]: '' }));
    };

    const handleToggleAlertChannel = (channelId: number) => {
        if (readOnly) return;
        commitConfig((prev) => {
            const exists = prev.alertChannelIds.includes(channelId);
            return {
                ...prev,
                alertChannelIds: exists
                    ? prev.alertChannelIds.filter((id) => id !== channelId)
                    : [...prev.alertChannelIds, channelId],
            };
        });
    };

    const handleTestRun = async () => {
        if (groupId == null || dataSourceId == null) {
            setTestError('请先在顶部工具栏选择目标数据源后再调试校验');
            return;
        }
        setTesting(true);
        setTestError('');
        setTestResult(null);
        try {
            const paramsPayload: Record<string, string> = {};
            for (const key of referencedParams) {
                if (testParams[key] != null && testParams[key].trim() !== '') {
                    paramsPayload[key] = testParams[key].trim();
                }
            }
            const res = await testRunQualityCheck(groupId, {
                dataSourceId,
                config,
                parameters: paramsPayload,
            });
            setTestResult(res);
        } catch (err) {
            setTestError(getErrorMessage(err, '调试数据质量校验失败'));
        } finally {
            setTesting(false);
        }
    };

    const availableParamKeys = useMemo(
        () => parameterDefinitions.map((d) => d.key),
        [parameterDefinitions],
    );

    return (
        <div className="dq-panel">
            <div className="dq-panel__inner">
                {dataSourceId == null ? (
                    <div className="dq-banner is-info" role="status">
                        <Database size={15} />
                        <span>请先在顶部工具栏选择目标数据源（支持 MySQL / PostgreSQL / ClickHouse / Hive），随后即可选择库表与列并调试校验。</span>
                    </div>
                ) : null}

                {/* Section 1: Target table & WHERE filter */}
                <section className="dq-card">
                    <div className="dq-card__header">
                        <div>
                            <h3 className="dq-card__title">校验对象与过滤条件</h3>
                            <p className="dq-card__sub">
                                {hasAnyNonCustomRule
                                    ? '内置规则将作用于以下目标表；建议填写分区过滤条件（如 dt = ^[bizdate]，运行时自动安全转义加引号，兼容旧版 \'${bizdate}\'）。'
                                    : '当前仅使用自定义 SQL 断言；目标库将作为默认上下文库。'}
                            </p>
                        </div>
                        <div className="dq-timeout-field">
                            <label htmlFor="dq-timeout">单条超时</label>
                            <input
                                id="dq-timeout"
                                type="number"
                                min={5}
                                max={300}
                                value={timeoutInput}
                                disabled={readOnly}
                                onChange={(e) => {
                                    const raw = e.target.value;
                                    setTimeoutInput(raw);
                                    const parsed = Number(raw);
                                    if (Number.isFinite(parsed) && parsed >= 5 && parsed <= 300) {
                                        commitConfig((prev) => ({ ...prev, timeoutSeconds: Math.round(parsed) }));
                                    }
                                }}
                                onBlur={() => {
                                    const parsed = Number(timeoutInput);
                                    const clamped = Number.isFinite(parsed) && parsed > 0
                                        ? Math.max(5, Math.min(300, Math.round(parsed)))
                                        : 60;
                                    setTimeoutInput(String(clamped));
                                    if (clamped !== config.timeoutSeconds) {
                                        commitConfig((prev) => ({ ...prev, timeoutSeconds: clamped }));
                                    }
                                }}
                            />
                            <span>秒</span>
                        </div>
                    </div>

                    <div className="dq-target-grid">
                        <div className="dq-field">
                            <label htmlFor="dq-database-select">数据库</label>
                            {databaseOptions.length > 0 && !manualTableMode ? (
                                <SimpleSelect
                                    id="dq-database-select"
                                    ariaLabel="选择目标数据库"
                                    value={config.database}
                                    options={databaseOptions}
                                    placeholder={databasesQuery.isLoading ? '加载数据库中…' : '选择数据库'}
                                    disabled={readOnly || dataSourceId == null}
                                    menuContainer={menuContainer}
                                    className="dq-select"
                                    onChange={(val) => {
                                        commitConfig((prev) => ({ ...prev, database: val, table: '' }));
                                    }}
                                />
                            ) : (
                                <input
                                    id="dq-database-select"
                                    type="text"
                                    className="dq-input"
                                    placeholder="输入数据库名（可选）"
                                    value={config.database}
                                    disabled={readOnly}
                                    onChange={(e) => commitConfig((prev) => ({ ...prev, database: e.target.value }))}
                                />
                            )}
                        </div>

                        <div className="dq-field">
                            <div className="dq-field__label-row">
                                <label htmlFor="dq-table-select">目标表{hasAnyNonCustomRule ? <span className="dq-req">*</span> : null}</label>
                                {!readOnly && dataSourceId != null ? (
                                    <button
                                        type="button"
                                        className="dq-link-btn"
                                        onClick={() => setManualTableMode((v) => !v)}
                                    >
                                        {manualTableMode ? '切换下拉选择' : '手动输入'}
                                    </button>
                                ) : null}
                            </div>
                            {!manualTableMode && tableOptions.length > 0 ? (
                                <SimpleSelect
                                    id="dq-table-select"
                                    ariaLabel="选择目标表"
                                    value={config.table}
                                    options={tableOptions}
                                    placeholder={tablesQuery.isLoading ? '加载表列表中…' : '选择目标表'}
                                    disabled={readOnly || dataSourceId == null || !config.database.trim()}
                                    menuContainer={menuContainer}
                                    className="dq-select"
                                    onChange={(val) => commitConfig((prev) => ({ ...prev, table: val }))}
                                />
                            ) : (
                                <input
                                    id="dq-table-select"
                                    type="text"
                                    className="dq-input dq-mono"
                                    placeholder="输入表名，如 dwd_orders_d"
                                    value={config.table}
                                    disabled={readOnly}
                                    onChange={(e) => commitConfig((prev) => ({ ...prev, table: e.target.value }))}
                                />
                            )}
                        </div>
                    </div>

                    <div className="dq-field" style={{ marginTop: 10 }}>
                        <div className="dq-field__label-row">
                            <label htmlFor="dq-where-input">分区 / 过滤条件（WHERE，可选）</label>
                            {availableParamKeys.length > 0 && !readOnly ? (
                                <div className="dq-param-pills">
                                    <span className="dq-param-pills__label">插入参数：</span>
                                    {availableParamKeys.slice(0, 6).map((k) => (
                                        <button
                                            key={k}
                                            type="button"
                                            className="dq-param-pill"
                                            onClick={() => handleInsertWhereParam(k)}
                                        >
                                            {`^[${k}]`}
                                        </button>
                                    ))}
                                </div>
                            ) : null}
                        </div>
                        <input
                            ref={whereInputRef}
                            id="dq-where-input"
                            type="text"
                            className="dq-input dq-mono"
                            placeholder="例如：dt = ^[bizdate]（无需手写引号，留空则校验全表）"
                            value={config.whereClause}
                            disabled={readOnly}
                            onChange={(e) => commitConfig((prev) => ({ ...prev, whereClause: e.target.value }))}
                        />
                    </div>
                </section>

                {/* Section 2: Quality rules */}
                <section className="dq-card">
                    <div className="dq-card__header">
                        <div>
                            <h3 className="dq-card__title">
                                校验规则
                                <span className="dq-rule-summary">
                                    共 {config.rules.length} 条 · 强规则 {blockRuleCount} / 弱规则 {warnRuleCount}
                                </span>
                            </h3>
                            <p className="dq-card__sub">
                                强规则不通过将导致任务执行失败并阻断下游；弱规则不通过时推送告警并放行下游。
                            </p>
                        </div>
                        {!readOnly ? (
                            <div className="dq-add-bar" role="group" aria-label="添加校验规则模板">
                                <Button type="button" variant="outline" size="sm" onClick={() => handleAddRule('ROW_COUNT')}>
                                    <Plus size={12} /> 行数
                                </Button>
                                <Button type="button" variant="outline" size="sm" onClick={() => handleAddRule('UNIQUE_CHECK')}>
                                    <Plus size={12} /> 唯一性
                                </Button>
                                <Button type="button" variant="outline" size="sm" onClick={() => handleAddRule('NULL_COUNT')}>
                                    <Plus size={12} /> 空值
                                </Button>
                                <Button type="button" variant="outline" size="sm" onClick={() => handleAddRule('VALUE_RANGE')}>
                                    <Plus size={12} /> 数值范围
                                </Button>
                                <Button type="button" variant="outline" size="sm" onClick={() => handleAddRule('CUSTOM_SQL')}>
                                    <Plus size={12} /> 自定义 SQL
                                </Button>
                            </div>
                        ) : null}
                    </div>

                    {config.rules.length === 0 ? (
                        <div className="dq-empty-rules">
                            暂未配置校验规则，点击右上角模板按钮快速添加。
                        </div>
                    ) : (
                        <div className="dq-rule-list">
                            {config.rules.map((rule) => {
                                const isNullRule = rule.type === 'NULL_COUNT' || rule.type === 'NULL_RATE';
                                const needsSingleCol = isNullRule || rule.type === 'VALUE_RANGE';
                                return (
                                    <div key={rule.id} className={`dq-rule-item${!rule.enabled ? ' is-disabled' : ''}`}>
                                        <div className="dq-rule-item__head">
                                            <label className="dq-rule-enable" title={rule.enabled ? '已启用' : '已停用'}>
                                                <input
                                                    type="checkbox"
                                                    checked={rule.enabled}
                                                    disabled={readOnly}
                                                    onChange={(e) => handleUpdateRule(rule.id, { enabled: e.target.checked })}
                                                />
                                            </label>
                                            <input
                                                type="text"
                                                aria-label="规则名称"
                                                className="dq-rule-name-input"
                                                placeholder="输入规则名称"
                                                value={rule.name}
                                                disabled={readOnly}
                                                onChange={(e) => handleUpdateRule(rule.id, { name: e.target.value })}
                                            />
                                            <span className="dq-type-pill">{RULE_TYPE_LABELS[rule.type]}</span>
                                            <div className="dq-severity-seg" role="group" aria-label="失败策略">
                                                {(['BLOCK', 'WARN'] as QualitySeverity[]).map((sev) => (
                                                    <button
                                                        key={sev}
                                                        type="button"
                                                        disabled={readOnly}
                                                        aria-pressed={rule.severity === sev}
                                                        className={`dq-severity-btn is-${sev.toLowerCase()}${rule.severity === sev ? ' is-active' : ''}`}
                                                        onClick={() => handleUpdateRule(rule.id, { severity: sev })}
                                                    >
                                                        {sev === 'BLOCK' ? '强规则·阻断' : '弱规则·告警'}
                                                    </button>
                                                ))}
                                            </div>
                                            {!readOnly ? (
                                                <button
                                                    type="button"
                                                    className="dq-icon-danger-btn"
                                                    aria-label={`删除规则 ${rule.name || rule.id}`}
                                                    onClick={() => handleDeleteRule(rule.id)}
                                                >
                                                    <Trash2 size={14} />
                                                </button>
                                            ) : null}
                                        </div>

                                        <div className="dq-rule-item__body">
                                            {/* Null check mode switch */}
                                            {isNullRule ? (
                                                <div className="dq-inline-row">
                                                    <span className="dq-inline-label">统计方式</span>
                                                    <div className="dq-mini-seg">
                                                        <button
                                                            type="button"
                                                            disabled={readOnly}
                                                            className={rule.type === 'NULL_COUNT' ? 'is-active' : ''}
                                                            onClick={() => handleUpdateRule(rule.id, { type: 'NULL_COUNT', operator: 'EQ', expectedValue: 0 })}
                                                        >
                                                            空值行数
                                                        </button>
                                                        <button
                                                            type="button"
                                                            disabled={readOnly}
                                                            className={rule.type === 'NULL_RATE' ? 'is-active' : ''}
                                                            onClick={() => handleUpdateRule(rule.id, { type: 'NULL_RATE', operator: 'LTE', expectedValue: 5 })}
                                                        >
                                                            空值率 (%)
                                                        </button>
                                                    </div>
                                                </div>
                                            ) : null}

                                            {/* Multi-column selector for UNIQUE_CHECK */}
                                            {rule.type === 'UNIQUE_CHECK' ? (
                                                <div className="dq-col-block">
                                                    <span className="dq-inline-label">唯一键列</span>
                                                    <div className="dq-col-editor">
                                                        {rule.columns.length > 0 ? (
                                                            <div className="dq-col-chips">
                                                                {rule.columns.map((c) => (
                                                                    <span key={c} className="dq-col-chip">
                                                                        <span>{c}</span>
                                                                        {!readOnly ? (
                                                                            <button type="button" aria-label={`移除列 ${c}`} onClick={() => handleToggleColumn(rule, c)}>
                                                                                <X size={11} />
                                                                            </button>
                                                                        ) : null}
                                                                    </span>
                                                                ))}
                                                            </div>
                                                        ) : null}
                                                        {!readOnly ? (
                                                            <div className="dq-col-picker-row">
                                                                {columnOptions.length > 0 ? (
                                                                    <SimpleSelect
                                                                        value=""
                                                                        options={columnOptions.filter((o) => !rule.columns.includes(o.value))}
                                                                        placeholder="从表字段添加列…"
                                                                        menuContainer={menuContainer}
                                                                        className="dq-select dq-select--sm"
                                                                        onChange={(val) => {
                                                                            if (val) handleToggleColumn(rule, val);
                                                                        }}
                                                                    />
                                                                ) : null}
                                                                <input
                                                                    type="text"
                                                                    className="dq-input dq-input--sm dq-mono"
                                                                    placeholder="或手动输入列名回车"
                                                                    value={columnDrafts[rule.id] ?? ''}
                                                                    onChange={(e) => setColumnDrafts((prev) => ({ ...prev, [rule.id]: e.target.value }))}
                                                                    onKeyDown={(e) => {
                                                                        if (e.key === 'Enter') {
                                                                            e.preventDefault();
                                                                            handleAddCustomColumn(rule);
                                                                        }
                                                                    }}
                                                                />
                                                                <Button type="button" variant="outline" size="sm" onClick={() => handleAddCustomColumn(rule)}>
                                                                    添加
                                                                </Button>
                                                            </div>
                                                        ) : null}
                                                    </div>
                                                </div>
                                            ) : null}

                                            {/* Single column selector for NULL_* and VALUE_RANGE */}
                                            {needsSingleCol ? (
                                                <div className="dq-inline-row">
                                                    <span className="dq-inline-label">目标字段</span>
                                                    {columnOptions.length > 0 ? (
                                                        <SimpleSelect
                                                            value={rule.columns[0] ?? ''}
                                                            options={columnOptions}
                                                            placeholder="选择字段"
                                                            disabled={readOnly}
                                                            menuContainer={menuContainer}
                                                            className="dq-select dq-select--sm"
                                                            onChange={(val) => handleUpdateRule(rule.id, { columns: val ? [val] : [] })}
                                                        />
                                                    ) : (
                                                        <input
                                                            type="text"
                                                            className="dq-input dq-input--sm dq-mono"
                                                            placeholder="输入字段名，如 user_id"
                                                            value={rule.columns[0] ?? ''}
                                                            disabled={readOnly}
                                                            onChange={(e) => handleUpdateRule(rule.id, { columns: e.target.value.trim() ? [e.target.value.trim()] : [] })}
                                                        />
                                                    )}
                                                </div>
                                            ) : null}

                                            {/* Custom SQL textarea */}
                                            {rule.type === 'CUSTOM_SQL' ? (
                                                <div className="dq-custom-sql-wrap">
                                                    <div className="dq-custom-sql-head">
                                                        <span className="dq-inline-label">
                                                            <Code2 size={13} /> 只读断言 SQL
                                                        </span>
                                                        <span className="dq-security-note">
                                                            仅允许单条只读 SELECT / WITH 查询，须返回 1 行 1 列数字
                                                        </span>
                                                    </div>
                                                    <textarea
                                                        aria-label="自定义只读断言 SQL"
                                                        className="dq-sql-textarea"
                                                        rows={3}
                                                        placeholder="例如：SELECT COUNT(*) FROM dwd_orders WHERE dt = ^[bizdate] AND amount < 0"
                                                        value={rule.customSql}
                                                        disabled={readOnly}
                                                        onChange={(e) => handleUpdateRule(rule.id, { customSql: e.target.value })}
                                                    />
                                                </div>
                                            ) : null}

                                            {/* Threshold condition row */}
                                            {rule.type === 'VALUE_RANGE' ? (
                                                <div className="dq-inline-row">
                                                    <span className="dq-inline-label">允许区间</span>
                                                    <input
                                                        type="number"
                                                        step="any"
                                                        className="dq-input dq-num-input"
                                                        placeholder="最小值（可选）"
                                                        value={rule.expectedMin ?? ''}
                                                        disabled={readOnly}
                                                        onChange={(e) => handleUpdateRule(rule.id, { expectedMin: parseNullableNumber(e.target.value) })}
                                                    />
                                                    <span className="dq-sep">至</span>
                                                    <input
                                                        type="number"
                                                        step="any"
                                                        className="dq-input dq-num-input"
                                                        placeholder="最大值（可选）"
                                                        value={rule.expectedMax ?? ''}
                                                        disabled={readOnly}
                                                        onChange={(e) => handleUpdateRule(rule.id, { expectedMax: parseNullableNumber(e.target.value) })}
                                                    />
                                                    <span className="dq-hint-text">越界行数需为 0</span>
                                                </div>
                                            ) : (
                                                <div className="dq-inline-row">
                                                    <span className="dq-inline-label">
                                                        {rule.type === 'UNIQUE_CHECK'
                                                            ? '重复行数'
                                                            : rule.type === 'NULL_COUNT'
                                                                ? '空值行数'
                                                                : rule.type === 'NULL_RATE'
                                                                    ? '空值率'
                                                                    : rule.type === 'ROW_COUNT'
                                                                        ? '总行数'
                                                                        : '查询结果'}
                                                    </span>
                                                    <SimpleSelect
                                                        value={rule.operator}
                                                        options={OPERATOR_OPTIONS}
                                                        disabled={readOnly}
                                                        menuContainer={menuContainer}
                                                        className="dq-select dq-select--op"
                                                        onChange={(val) => handleUpdateRule(rule.id, { operator: val as QualityOperator })}
                                                    />
                                                    {rule.operator === 'BETWEEN' ? (
                                                        <>
                                                            <input
                                                                type="number"
                                                                step="any"
                                                                className="dq-input dq-num-input"
                                                                placeholder="最小值"
                                                                value={rule.expectedMin ?? ''}
                                                                disabled={readOnly}
                                                                onChange={(e) => handleUpdateRule(rule.id, { expectedMin: parseNullableNumber(e.target.value) })}
                                                            />
                                                            <span className="dq-sep">~</span>
                                                            <input
                                                                type="number"
                                                                step="any"
                                                                className="dq-input dq-num-input"
                                                                placeholder="最大值"
                                                                value={rule.expectedMax ?? ''}
                                                                disabled={readOnly}
                                                                onChange={(e) => handleUpdateRule(rule.id, { expectedMax: parseNullableNumber(e.target.value) })}
                                                            />
                                                        </>
                                                    ) : (
                                                        <input
                                                            type="number"
                                                            step="any"
                                                            className="dq-input dq-num-input"
                                                            placeholder="期望阈值"
                                                            value={rule.expectedValue ?? ''}
                                                            disabled={readOnly}
                                                            onChange={(e) => handleUpdateRule(rule.id, { expectedValue: parseNullableNumber(e.target.value) })}
                                                        />
                                                    )}
                                                    {rule.type === 'NULL_RATE' ? <span className="dq-sep">%</span> : null}
                                                </div>
                                            )}
                                        </div>
                                    </div>
                                );
                            })}
                        </div>
                    )}
                </section>

                {/* Section 3: Weak-rule Alert Channels */}
                {hasEnabledWarnRule ? (
                    <section className="dq-card">
                        <div className="dq-card__header">
                            <div>
                                <h3 className="dq-card__title">
                                    <Bell size={14} /> 弱规则告警渠道
                                </h3>
                                <p className="dq-card__sub">
                                    当弱规则不通过时，将自动推送质量告警至已选渠道（任务继续放行下游）。
                                </p>
                            </div>
                        </div>
                        {enabledChannels.length === 0 ? (
                            <div className="dq-hint-box">
                                当前项目组尚未配置已启用的通知渠道，可前往「项目组设置 → 通知渠道」添加飞书/企微/钉钉机器人。
                            </div>
                        ) : (
                            <div className="dq-channel-pills">
                                {enabledChannels.map((ch) => {
                                    const active = config.alertChannelIds.includes(ch.id);
                                    return (
                                        <button
                                            key={ch.id}
                                            type="button"
                                            disabled={readOnly}
                                            aria-pressed={active}
                                            className={`dq-channel-pill${active ? ' is-active' : ''}`}
                                            onClick={() => handleToggleAlertChannel(ch.id)}
                                        >
                                            {active ? <Check size={12} /> : null}
                                            <span>{ch.name}</span>
                                            <span className="dq-channel-pill__type">{getAlertChannelTypeLabel(ch.channelType)}</span>
                                        </button>
                                    );
                                })}
                            </div>
                        )}
                    </section>
                ) : null}

                {/* Section 4: Instant Debug Run */}
                {!readOnly ? (
                    <section className="dq-card dq-test-card">
                        <div className="dq-card__header">
                            <div>
                                <h3 className="dq-card__title">校验调试</h3>
                                <p className="dq-card__sub">
                                    实时执行当前启用的规则检查（走只读与超时护栏，不会推送真实告警或写入运维记录）。
                                </p>
                            </div>
                            <Button
                                type="button"
                                size="sm"
                                disabled={testing || dataSourceId == null || config.rules.every((r) => !r.enabled)}
                                onClick={() => void handleTestRun()}
                            >
                                {testing ? <LoaderCircle size={14} className="animate-spin" /> : <Play size={14} />}
                                {testing ? '校验中…' : '调试校验'}
                            </Button>
                        </div>

                        {referencedParams.length > 0 ? (
                            <div className="dq-test-params">
                                <span className="dq-test-params__label">调试参数值：</span>
                                {referencedParams.map((key) => (
                                    <label key={key} className="dq-test-param-item">
                                        <span>{key}</span>
                                        <input
                                            type="text"
                                            className="dq-input dq-input--sm dq-mono"
                                            placeholder={`输入 ${key}`}
                                            value={testParams[key] ?? ''}
                                            onChange={(e) => {
                                                touchedParamsRef.current.add(key);
                                                setTestParams((prev) => ({ ...prev, [key]: e.target.value }));
                                            }}
                                        />
                                    </label>
                                ))}
                            </div>
                        ) : null}

                        {testError ? (
                            <div className="dq-banner is-error" role="alert">
                                <AlertTriangle size={14} />
                                <span>{testError}</span>
                            </div>
                        ) : null}

                        {testResult ? (
                            <div className="dq-test-result">
                                <div className={`dq-result-summary is-${testResult.overallStatus.toLowerCase()}`}>
                                    {testResult.overallStatus === 'PASSED' ? (
                                        <CheckCircle2 size={15} />
                                    ) : testResult.overallStatus === 'WARNED' ? (
                                        <AlertTriangle size={15} />
                                    ) : (
                                        <ShieldAlert size={15} />
                                    )}
                                    <strong>
                                        {testResult.overallStatus === 'PASSED'
                                            ? '全部规则校验通过'
                                            : testResult.overallStatus === 'WARNED'
                                                ? `存在 ${testResult.warnedRules} 条弱规则告警（放行下游）`
                                                : `存在 ${testResult.blockedRules} 条强规则阻断（将拦截下游）`}
                                    </strong>
                                    <span className="dq-result-summary__meta">
                                        通过 {testResult.passedRules}/{testResult.totalRules} · 耗时 {testResult.durationMs} ms
                                    </span>
                                </div>

                                <QualityResultsTable run={testResult} />
                            </div>
                        ) : null}
                    </section>
                ) : (
                    <div className="dq-banner is-info">
                        <ShieldCheck size={14} />
                        <span>当前为线上只读快照视图，不可修改规则或执行调试。</span>
                    </div>
                )}
            </div>
        </div>
    );
}

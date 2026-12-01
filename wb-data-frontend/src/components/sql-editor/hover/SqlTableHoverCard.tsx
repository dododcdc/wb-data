import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { Check, Copy, FileCode2, Loader2, Search, Table2, X } from 'lucide-react';
import { formatCopiedColumns } from './sqlTableHoverTarget';
import type { SqlTableHoverCardState } from './useSqlTableHoverCard';
import './SqlTableHoverCard.css';

export interface SqlTableHoverCardProps {
    state: SqlTableHoverCardState | null;
    portalContainer?: HTMLElement | null;
    onClose: () => void;
    onMouseEnter: () => void;
    onMouseLeave: () => void;
    onInteractionLockChange: (locked: boolean) => void;
    onLoadTableDdl?: () => Promise<string | null>;
}

const CARD_WIDTH_PX = 368;
const CARD_MAX_HEIGHT_PX = 368;
const VIEWPORT_PADDING_PX = 12;
const ANCHOR_GAP_PX = 6;
const FILTER_THRESHOLD = 8;

async function writeTextToClipboard(text: string): Promise<boolean> {
    if (!text) return false;
    try {
        if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
            await navigator.clipboard.writeText(text);
            return true;
        }
    } catch {
        // 降级到 execCommand
    }
    try {
        const textarea = document.createElement('textarea');
        textarea.value = text;
        textarea.setAttribute('readonly', 'true');
        textarea.style.position = 'fixed';
        textarea.style.opacity = '0';
        textarea.style.left = '-9999px';
        document.body.appendChild(textarea);
        textarea.select();
        const ok = document.execCommand('copy');
        document.body.removeChild(textarea);
        return ok;
    } catch {
        return false;
    }
}

export function SqlTableHoverCard({
    state,
    portalContainer,
    onClose,
    onMouseEnter,
    onMouseLeave,
    onInteractionLockChange,
    onLoadTableDdl,
}: SqlTableHoverCardProps) {
    const cardRef = useRef<HTMLDivElement | null>(null);
    const copyResetTimerRef = useRef<number | null>(null);
    const ddlResetTimerRef = useRef<number | null>(null);

    const [selectedNames, setSelectedNames] = useState<Set<string>>(new Set());
    const [lastClickedName, setLastClickedName] = useState<string | null>(null);
    const [filterText, setFilterText] = useState('');
    const [includeAlias, setIncludeAlias] = useState(false);
    const [copiedScope, setCopiedScope] = useState<string | null>(null);
    const [ddlStatus, setDdlStatus] = useState<'idle' | 'loading' | 'copied' | 'error'>('idle');

    const targetKey = state?.candidate.targetKey ?? '';

    // 切换悬停目标时重置内部选择状态
    useEffect(() => {
        setSelectedNames(new Set());
        setLastClickedName(null);
        setFilterText('');
        setIncludeAlias(false);
        setCopiedScope(null);
        setDdlStatus('idle');
        if (ddlResetTimerRef.current !== null) {
            window.clearTimeout(ddlResetTimerRef.current);
            ddlResetTimerRef.current = null;
        }
        onInteractionLockChange(false);
    }, [onInteractionLockChange, targetKey]);

    // 同步交互锁定状态（勾选任意字段、输入筛选词或正在拉取建表语句时锁定卡片）
    useEffect(() => {
        if (!state) return;
        const locked = selectedNames.size > 0 || filterText.trim().length > 0 || ddlStatus === 'loading';
        onInteractionLockChange(locked);
    }, [ddlStatus, filterText, onInteractionLockChange, selectedNames.size, state]);

    useEffect(() => {
        return () => {
            if (copyResetTimerRef.current !== null) {
                window.clearTimeout(copyResetTimerRef.current);
            }
            if (ddlResetTimerRef.current !== null) {
                window.clearTimeout(ddlResetTimerRef.current);
            }
        };
    }, []);

    // 点击外部或按 Escape 关闭卡片（stopPropagation 防止误关外层全屏弹窗）
    useEffect(() => {
        if (!state) return;

        const handleMouseDown = (event: MouseEvent) => {
            if (cardRef.current && !cardRef.current.contains(event.target as Node)) {
                onClose();
            }
        };

        const handleKeyDown = (event: KeyboardEvent) => {
            if (event.key === 'Escape') {
                event.preventDefault();
                event.stopPropagation();
                onClose();
            }
        };

        document.addEventListener('mousedown', handleMouseDown, true);
        document.addEventListener('keydown', handleKeyDown, true);
        return () => {
            document.removeEventListener('mousedown', handleMouseDown, true);
            document.removeEventListener('keydown', handleKeyDown, true);
        };
    }, [onClose, state]);

    const columns = useMemo(() => state?.columns ?? [], [state?.columns]);
    const showFilter = columns.length > FILTER_THRESHOLD;

    const visibleColumns = useMemo(() => {
        const keyword = filterText.trim().toLowerCase();
        if (!keyword) return columns;
        return columns.filter(
            (col) =>
                col.name.toLowerCase().includes(keyword)
                || (col.remarks && col.remarks.toLowerCase().includes(keyword)),
        );
    }, [columns, filterText]);

    const positionStyle = useMemo(() => {
        if (!state) return undefined;
        const vw = typeof window !== 'undefined' ? window.innerWidth : 1280;
        const vh = typeof window !== 'undefined' ? window.innerHeight : 800;

        const left = Math.max(
            VIEWPORT_PADDING_PX,
            Math.min(state.anchorRect.left, vw - CARD_WIDTH_PX - VIEWPORT_PADDING_PX),
        );

        const spaceBelow = vh - state.anchorRect.bottom - VIEWPORT_PADDING_PX;
        const spaceAbove = state.anchorRect.top - VIEWPORT_PADDING_PX;
        const openAbove = spaceBelow < CARD_MAX_HEIGHT_PX + ANCHOR_GAP_PX && spaceAbove > spaceBelow;

        if (openAbove) {
            return {
                left,
                bottom: Math.max(VIEWPORT_PADDING_PX, vh - state.anchorRect.top + ANCHOR_GAP_PX),
            };
        }

        return {
            left,
            top: Math.max(VIEWPORT_PADDING_PX, state.anchorRect.bottom + ANCHOR_GAP_PX),
        };
    }, [state]);

    const clearCopiedFeedback = useCallback(() => {
        if (copyResetTimerRef.current !== null) {
            window.clearTimeout(copyResetTimerRef.current);
            copyResetTimerRef.current = null;
        }
        setCopiedScope(null);
    }, []);

    const handleRowToggle = useCallback((colName: string, shiftKey: boolean) => {
        clearCopiedFeedback();
        setSelectedNames((prev) => {
            const next = new Set(prev);
            if (shiftKey && lastClickedName) {
                const startIdx = visibleColumns.findIndex((c) => c.name === lastClickedName);
                const endIdx = visibleColumns.findIndex((c) => c.name === colName);
                if (startIdx !== -1 && endIdx !== -1) {
                    const [from, to] = startIdx <= endIdx ? [startIdx, endIdx] : [endIdx, startIdx];
                    for (let i = from; i <= to; i += 1) {
                        next.add(visibleColumns[i].name);
                    }
                    return next;
                }
            }

            if (next.has(colName)) {
                next.delete(colName);
            } else {
                next.add(colName);
            }
            return next;
        });
        setLastClickedName(colName);
    }, [clearCopiedFeedback, lastClickedName, visibleColumns]);

    const handleToggleSelectAll = useCallback(() => {
        if (visibleColumns.length === 0) return;
        clearCopiedFeedback();
        const allVisibleSelected = visibleColumns.every((col) => selectedNames.has(col.name));
        setSelectedNames((prev) => {
            const next = new Set(prev);
            if (allVisibleSelected) {
                visibleColumns.forEach((col) => next.delete(col.name));
            } else {
                visibleColumns.forEach((col) => next.add(col.name));
            }
            return next;
        });
    }, [clearCopiedFeedback, selectedNames, visibleColumns]);

    const triggerCopy = useCallback(async (names: string[], scopeKey: string) => {
        if (names.length === 0 || !state) return;
        const aliasPrefix = includeAlias ? state.candidate.alias : undefined;
        const formatted = formatCopiedColumns(names, aliasPrefix);
        const copied = await writeTextToClipboard(formatted);
        if (!copied) return;

        setCopiedScope(scopeKey);
        if (copyResetTimerRef.current !== null) {
            window.clearTimeout(copyResetTimerRef.current);
        }
        copyResetTimerRef.current = window.setTimeout(() => {
            copyResetTimerRef.current = null;
            setCopiedScope(null);
        }, 1200);
    }, [includeAlias, state]);

    const handleCopyColumns = useCallback(() => {
        const targetNames = selectedNames.size > 0
            ? columns.filter((col) => selectedNames.has(col.name)).map((col) => col.name)
            : columns.map((col) => col.name);
        void triggerCopy(targetNames, 'columns');
    }, [columns, selectedNames, triggerCopy]);

    const handleCopyDdl = useCallback(async () => {
        if (!onLoadTableDdl || ddlStatus === 'loading' || !state) return;
        const currentTargetKey = state.candidate.targetKey;
        setDdlStatus('loading');

        try {
            const ddl = await onLoadTableDdl();
            if (cardRef.current === null || targetKey !== currentTargetKey) {
                return;
            }
            const trimmedDdl = ddl?.trim() ?? '';
            if (!trimmedDdl) {
                setDdlStatus('error');
            } else {
                const copied = await writeTextToClipboard(trimmedDdl);
                setDdlStatus(copied ? 'copied' : 'error');
            }
        } catch {
            if (targetKey === currentTargetKey) {
                setDdlStatus('error');
            }
        }

        if (ddlResetTimerRef.current !== null) {
            window.clearTimeout(ddlResetTimerRef.current);
        }
        ddlResetTimerRef.current = window.setTimeout(() => {
            ddlResetTimerRef.current = null;
            setDdlStatus((current) => (current === 'copied' || current === 'error' ? 'idle' : current));
        }, 1600);
    }, [ddlStatus, onLoadTableDdl, state, targetKey]);

    if (!state) {
        return null;
    }

    const { candidate, loading, error } = state;
    const selectedCount = selectedNames.size;
    const isPartialSelection = selectedCount > 0 && selectedCount < columns.length;
    const allVisibleSelected = visibleColumns.length > 0 && visibleColumns.every((col) => selectedNames.has(col.name));

    const content = (
        <div
            ref={cardRef}
            className="sql-table-hover-card"
            data-slot="sql-table-hover-card"
            data-testid="sql-table-hover-card"
            role="dialog"
            aria-label={`${candidate.displayName} 字段列表`}
            style={positionStyle}
            onMouseEnter={onMouseEnter}
            onMouseLeave={onMouseLeave}
            onKeyDown={(e) => {
                if (e.key === 'Escape') {
                    e.stopPropagation();
                }
            }}
        >
            <div className="sql-table-hover-header">
                <div className="sql-table-hover-title-row">
                    <div className="sql-table-hover-title-main">
                        <Table2 size={14} className="sql-table-hover-icon" aria-hidden="true" />
                        <span className="sql-table-hover-name" title={candidate.displayName}>
                            {candidate.displayName}
                        </span>
                        <span className="sql-table-hover-badge">
                            {candidate.kind === 'cte' ? 'CTE' : `${columns.length} 列`}
                        </span>
                    </div>
                    <div className="sql-table-hover-header-actions">
                        {candidate.kind === 'table' && onLoadTableDdl ? (
                            <button
                                type="button"
                                className={`sql-table-hover-ddl-btn ${ddlStatus !== 'idle' ? `is-${ddlStatus}` : ''}`.trim()}
                                onClick={() => void handleCopyDdl()}
                                disabled={ddlStatus === 'loading'}
                            >
                                {ddlStatus === 'loading' ? (
                                    <Loader2 size={12} className="animate-spin" aria-hidden="true" />
                                ) : ddlStatus === 'copied' ? (
                                    <Check size={12} aria-hidden="true" />
                                ) : (
                                    <FileCode2 size={12} aria-hidden="true" />
                                )}
                                <span>
                                    {ddlStatus === 'loading'
                                        ? '获取中...'
                                        : ddlStatus === 'copied'
                                            ? '已复制 DDL'
                                            : ddlStatus === 'error'
                                                ? '获取失败'
                                                : '复制建表语句'}
                                </span>
                            </button>
                        ) : null}
                        <button
                            type="button"
                            className="sql-table-hover-close"
                            aria-label="关闭字段卡片"
                            onClick={onClose}
                        >
                            <X size={14} aria-hidden="true" />
                        </button>
                    </div>
                </div>
                {candidate.remarks ? (
                    <div className="sql-table-hover-remarks" title={candidate.remarks}>
                        {candidate.remarks}
                    </div>
                ) : null}
                {showFilter ? (
                    <div className="sql-table-hover-search">
                        <Search size={12} className="sql-table-hover-search-icon" aria-hidden="true" />
                        <input
                            type="text"
                            value={filterText}
                            onChange={(e) => setFilterText(e.target.value)}
                            placeholder="筛选字段名或注释..."
                            aria-label="筛选字段名或注释"
                        />
                        {filterText ? (
                            <button
                                type="button"
                                className="sql-table-hover-search-clear"
                                aria-label="清空筛选"
                                onClick={() => setFilterText('')}
                            >
                                <X size={11} aria-hidden="true" />
                            </button>
                        ) : null}
                    </div>
                ) : null}
            </div>

            <div className="sql-table-hover-body">
                {loading ? (
                    <div className="sql-table-hover-status">
                        <Loader2 size={15} className="animate-spin" aria-hidden="true" />
                        <span>加载字段中...</span>
                    </div>
                ) : error ? (
                    <div className="sql-table-hover-status is-error">{error}</div>
                ) : columns.length === 0 ? (
                    <div className="sql-table-hover-status">暂无可用字段信息</div>
                ) : visibleColumns.length === 0 ? (
                    <div className="sql-table-hover-status">未找到匹配 “{filterText.trim()}” 的字段</div>
                ) : (
                    <ul className="sql-table-hover-list" role="listbox" aria-multiselectable="true">
                        {visibleColumns.map((col) => {
                            const checked = selectedNames.has(col.name);
                            const singleKey = `single:${col.name}`;
                            const isSingleCopied = copiedScope === singleKey;
                            return (
                                <li
                                    key={col.name}
                                    role="option"
                                    aria-selected={checked}
                                    className={`sql-table-hover-row ${checked ? 'is-selected' : ''}`.trim()}
                                    onClick={(e) => handleRowToggle(col.name, e.shiftKey)}
                                >
                                    <input
                                        type="checkbox"
                                        checked={checked}
                                        onChange={() => {}}
                                        onClick={(e) => {
                                            e.stopPropagation();
                                            handleRowToggle(col.name, e.shiftKey);
                                        }}
                                        aria-label={`选择字段 ${col.name}`}
                                        className="sql-table-hover-checkbox"
                                    />
                                    <div className="sql-table-hover-col-main">
                                        <div className="sql-table-hover-col-top">
                                            <span className="sql-table-hover-col-name" title={col.name}>
                                                {col.name}
                                            </span>
                                            {col.primaryKey ? (
                                                <span className="sql-table-hover-pk">PK</span>
                                            ) : null}
                                            <span className="sql-table-hover-col-type" title={col.type}>
                                                {col.type}
                                            </span>
                                        </div>
                                        {col.remarks ? (
                                            <div className="sql-table-hover-col-remarks" title={col.remarks}>
                                                {col.remarks}
                                            </div>
                                        ) : null}
                                    </div>
                                    <button
                                        type="button"
                                        className={`sql-table-hover-row-copy ${isSingleCopied ? 'is-copied' : ''}`.trim()}
                                        aria-label={`复制字段 ${col.name}`}
                                        title={`复制 ${includeAlias && candidate.alias ? `${candidate.alias}.${col.name}` : col.name}`}
                                        onClick={(e) => {
                                            e.stopPropagation();
                                            void triggerCopy([col.name], singleKey);
                                        }}
                                    >
                                        {isSingleCopied ? <Check size={12} /> : <Copy size={12} />}
                                    </button>
                                </li>
                            );
                        })}
                    </ul>
                )}
            </div>

            {columns.length > 0 ? (
                <div className="sql-table-hover-footer">
                    <div className="sql-table-hover-footer-left">
                        <button
                            type="button"
                            className="sql-table-hover-text-btn"
                            onClick={handleToggleSelectAll}
                        >
                            {allVisibleSelected ? '清空' : '全选'}
                        </button>
                        {selectedCount > 0 ? (
                            <span className="sql-table-hover-selected-count">
                                {selectedCount}/{columns.length}
                            </span>
                        ) : null}
                        {candidate.alias ? (
                            <label className="sql-table-hover-alias-toggle">
                                <input
                                    type="checkbox"
                                    checked={includeAlias}
                                    onChange={(e) => setIncludeAlias(e.target.checked)}
                                />
                                <span>带别名 ({candidate.alias}.)</span>
                            </label>
                        ) : null}
                    </div>
                    <div className="sql-table-hover-footer-actions">
                        <button
                            type="button"
                            className="sql-table-hover-btn sql-table-hover-btn-primary"
                            onClick={handleCopyColumns}
                        >
                            {copiedScope === 'columns' ? <Check size={12} /> : <Copy size={12} />}
                            <span>
                                {copiedScope === 'columns'
                                    ? '已复制'
                                    : isPartialSelection
                                        ? `复制已选 (${selectedCount})`
                                        : '复制全部'}
                            </span>
                        </button>
                    </div>
                </div>
            ) : null}
        </div>
    );

    const target = portalContainer ?? (typeof document !== 'undefined' ? document.body : null);
    return target ? createPortal(content, target) : content;
}

import { memo, useCallback, useEffect, useMemo, useRef, useState, type MouseEvent as ReactMouseEvent } from 'react';
import { useVirtualizer } from '@tanstack/react-virtual';
import { ArrowDown, ArrowUp, Copy, Eye, FileJson, FileSpreadsheet, KeyRound } from 'lucide-react';
import type { ColumnMetadata, QueryResult } from '../../../api/query';
import { CellValueModal } from './CellValueModal';
import {
    copyTextToClipboard,
    estimateColumnWidth,
    filterResultRows,
    formatCellText,
    formatRowAsJson,
    formatRowAsTsv,
    isNumericColumnType,
    measureAutoFitColumnWidth,
    sortResultRows,
    type IndexedResultRow,
} from './queryResultGridUtils';

export interface QueryResultGridProps {
    result: QueryResult;
    filterKeyword?: string;
    onClearFilter?: () => void;
    onFilteredCountChange?: (count: number) => void;
    onCopyFeedback?: (label: string) => void;
}

interface SortState {
    columnKey: string;
    columnName: string;
    direction: 'asc' | 'desc';
}

interface CellSelection {
    rowKey: number;
    colKey: string;
    colName: string;
    colType: string;
    rowNumber: number;
    rawValue: unknown;
    row: Record<string, unknown>;
}

interface ContextMenuState {
    x: number;
    y: number;
    cell: CellSelection;
}

const ROW_NUM_COL_WIDTH = 48;
const RESULT_ROW_ESTIMATE_HEIGHT = 34;
const CONTEXT_MENU_WIDTH = 172;
const CONTEXT_MENU_HEIGHT = 196;

interface ColumnMetaEntry {
    column: ColumnMetadata;
    colKey: string;
    isNumeric: boolean;
    width: number;
}

interface QueryResultRowProps {
    item: IndexedResultRow;
    columnMetaList: ColumnMetaEntry[];
    isActiveRow: boolean;
    activeColKey: string | null;
    onSelectCell: (selection: CellSelection) => void;
    onInspectCell: (selection: CellSelection) => void;
    onContextMenuCell: (event: ReactMouseEvent<HTMLTableCellElement>, selection: CellSelection) => void;
}

const QueryResultRow = memo(function QueryResultRow({
    item,
    columnMetaList,
    isActiveRow,
    activeColKey,
    onSelectCell,
    onInspectCell,
    onContextMenuCell,
}: QueryResultRowProps) {
    return (
        <tr className={isActiveRow ? 'is-active-row' : undefined}>
            <td className="query-row-num-col">{item.globalRowNumber}</td>
            {columnMetaList.map(({ column, colKey, isNumeric }) => {
                const rawValue = item.row[column.name];
                const isNull = rawValue === null || rawValue === undefined;
                const valueText = isNull ? 'NULL' : formatCellText(rawValue);
                const isSelectedCell = isActiveRow && activeColKey === colKey;

                const buildSelection = (): CellSelection => ({
                    rowKey: item.originalIndex,
                    colKey,
                    colName: column.name,
                    colType: column.type,
                    rowNumber: item.globalRowNumber,
                    rawValue,
                    row: item.row,
                });

                return (
                    <td
                        key={colKey}
                        className={`wb-list-cell-truncate ${isNumeric ? 'wb-list-cell-right query-cell-numeric' : ''} ${isSelectedCell ? 'is-active-cell' : ''}`.trim()}
                        onClick={() => onSelectCell(buildSelection())}
                        onDoubleClick={() => onInspectCell(buildSelection())}
                        onContextMenu={(event) => onContextMenuCell(event, buildSelection())}
                    >
                        {isNull ? (
                            <span className="query-cell-null" title="NULL">NULL</span>
                        ) : (
                            <span title={valueText}>{valueText}</span>
                        )}
                    </td>
                );
            })}
        </tr>
    );
});

export const QueryResultGrid = memo(function QueryResultGrid({
    result,
    filterKeyword = '',
    onClearFilter,
    onFilteredCountChange,
    onCopyFeedback,
}: QueryResultGridProps) {
    const [columnWidths, setColumnWidths] = useState<Record<string, number>>({});
    const [sortState, setSortState] = useState<SortState | null>(null);
    const [activeCell, setActiveCell] = useState<CellSelection | null>(null);
    const [contextMenu, setContextMenu] = useState<ContextMenuState | null>(null);
    const [inspectedCell, setInspectedCell] = useState<CellSelection | null>(null);

    const scrollContainerRef = useRef<HTMLDivElement>(null);
    const tableRef = useRef<HTMLTableElement>(null);
    const colRefs = useRef<Map<string, HTMLTableColElement>>(new Map());
    const contextMenuRef = useRef<HTMLDivElement>(null);
    const justResizedAtRef = useRef(0);
    const resizeCleanupRef = useRef<(() => void) | null>(null);

    const columnsSignature = useMemo(
        () => result.columns.map((col, idx) => `${idx}:${col.name}:${col.type}`).join('|'),
        [result.columns],
    );

    const initialColumnWidths = useMemo(() => {
        const widths: Record<string, number> = {};
        result.columns.forEach((column, index) => {
            const colKey = `${column.name}-${index}`;
            widths[colKey] = estimateColumnWidth(column, result.rows);
        });
        return widths;
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [columnsSignature]);

    useEffect(() => {
        setColumnWidths(initialColumnWidths);
    }, [initialColumnWidths]);

    useEffect(() => {
        setSortState(null);
        setActiveCell(null);
        setContextMenu(null);
        setInspectedCell(null);
    }, [result]);

    useEffect(() => {
        return () => {
            resizeCleanupRef.current?.();
            resizeCleanupRef.current = null;
        };
    }, []);

    const columnMetaList = useMemo(
        () => result.columns.map((column, index) => ({
            column,
            colKey: `${column.name}-${index}`,
            isNumeric: isNumericColumnType(column.type),
            width: columnWidths[`${column.name}-${index}`] ?? initialColumnWidths[`${column.name}-${index}`] ?? 140,
        })),
        [columnWidths, initialColumnWidths, result.columns],
    );

    const totalColumnsWidth = useMemo(
        () => ROW_NUM_COL_WIDTH + columnMetaList.reduce((sum, item) => sum + item.width, 0),
        [columnMetaList],
    );

    const baseRowOffset = ((result.page ?? 1) - 1) * (result.pageSize ?? result.rows.length);

    const indexedRows = useMemo<IndexedResultRow[]>(
        () => result.rows.map((row, originalIndex) => ({
            row,
            originalIndex,
            globalRowNumber: baseRowOffset + originalIndex + 1,
        })),
        [baseRowOffset, result.rows],
    );

    const filteredRows = useMemo(
        () => filterResultRows(indexedRows, result.columns, filterKeyword),
        [filterKeyword, indexedRows, result.columns],
    );

    const visibleRows = useMemo(
        () => (sortState ? sortResultRows(filteredRows, sortState.columnName, sortState.direction) : filteredRows),
        [filteredRows, sortState],
    );

    useEffect(() => {
        onFilteredCountChange?.(visibleRows.length);
    }, [onFilteredCountChange, visibleRows.length]);

    // Close context menu on Escape, outside mousedown, window resize, or scroll
    useEffect(() => {
        if (!contextMenu) return;

        const closeMenu = () => setContextMenu(null);
        const handleMouseDown = (event: MouseEvent) => {
            if (!contextMenuRef.current?.contains(event.target as Node)) {
                closeMenu();
            }
        };
        const handleKeyDown = (event: KeyboardEvent) => {
            if (event.key === 'Escape') {
                closeMenu();
            }
        };

        document.addEventListener('mousedown', handleMouseDown);
        document.addEventListener('keydown', handleKeyDown);
        window.addEventListener('resize', closeMenu);
        window.addEventListener('scroll', closeMenu, true);
        return () => {
            document.removeEventListener('mousedown', handleMouseDown);
            document.removeEventListener('keydown', handleKeyDown);
            window.removeEventListener('resize', closeMenu);
            window.removeEventListener('scroll', closeMenu, true);
        };
    }, [contextMenu]);

    const handleHeaderClick = useCallback((colKey: string, colName: string) => {
        if (Date.now() - justResizedAtRef.current < 180) {
            return;
        }
        setSortState((prev) => {
            if (!prev || prev.columnKey !== colKey) {
                return { columnKey: colKey, columnName: colName, direction: 'asc' };
            }
            if (prev.direction === 'asc') {
                return { columnKey: colKey, columnName: colName, direction: 'desc' };
            }
            return null;
        });
    }, []);

    const startColumnResize = useCallback((
        event: React.MouseEvent<HTMLSpanElement>,
        colKey: string,
        column: ColumnMetadata,
    ) => {
        event.preventDefault();
        event.stopPropagation();
        resizeCleanupRef.current?.();

        const startX = event.clientX;
        const startWidth = columnWidths[colKey] ?? estimateColumnWidth(column, result.rows);
        let latestWidth = startWidth;
        const colEl = colRefs.current.get(colKey);
        const baseTotalWidth = totalColumnsWidth;

        const handleMouseMove = (moveEvent: MouseEvent) => {
            const delta = moveEvent.clientX - startX;
            latestWidth = Math.min(720, Math.max(64, Math.round(startWidth + delta)));
            if (colEl) {
                colEl.style.width = `${latestWidth}px`;
            }
            if (tableRef.current) {
                tableRef.current.style.width = `${baseTotalWidth - startWidth + latestWidth}px`;
            }
        };

        const cleanup = () => {
            window.removeEventListener('mousemove', handleMouseMove);
            window.removeEventListener('mouseup', handleMouseUp);
            resizeCleanupRef.current = null;
        };

        const handleMouseUp = () => {
            justResizedAtRef.current = Date.now();
            cleanup();
            if (latestWidth !== startWidth) {
                setColumnWidths((prev) => ({ ...prev, [colKey]: latestWidth }));
            }
        };

        window.addEventListener('mousemove', handleMouseMove);
        window.addEventListener('mouseup', handleMouseUp);
        resizeCleanupRef.current = cleanup;
    }, [columnWidths, result.rows, totalColumnsWidth]);

    const handleAutoFitColumn = useCallback((
        event: React.MouseEvent<HTMLSpanElement>,
        colKey: string,
        column: ColumnMetadata,
    ) => {
        event.preventDefault();
        event.stopPropagation();
        justResizedAtRef.current = Date.now();
        const fitted = measureAutoFitColumnWidth(column, result.rows);
        setColumnWidths((prev) => ({ ...prev, [colKey]: fitted }));
    }, [result.rows]);

    const copyAndNotify = useCallback(async (text: string, label: string) => {
        const ok = await copyTextToClipboard(text);
        if (ok) {
            onCopyFeedback?.(label);
        }
    }, [onCopyFeedback]);

    const handleGridKeyDown = useCallback((event: React.KeyboardEvent<HTMLDivElement>) => {
        if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'c' && activeCell) {
            const selectedText = typeof window !== 'undefined' ? window.getSelection()?.toString() : '';
            if (selectedText) {
                return;
            }
            event.preventDefault();
            const cellText = activeCell.rawValue === null || activeCell.rawValue === undefined
                ? 'NULL'
                : formatCellText(activeCell.rawValue);
            void copyAndNotify(cellText, '已复制单元格内容');
        }
    }, [activeCell, copyAndNotify]);

    const handleSelectCell = useCallback((selection: CellSelection) => {
        setContextMenu(null);
        setActiveCell(selection);
    }, []);

    const handleInspectCell = useCallback((selection: CellSelection) => {
        setContextMenu(null);
        setActiveCell(selection);
        setInspectedCell(selection);
    }, []);

    const openContextMenu = useCallback((event: React.MouseEvent<HTMLTableCellElement>, selection: CellSelection) => {
        event.preventDefault();
        setActiveCell(selection);
        const viewportW = typeof window !== 'undefined' ? window.innerWidth : 1200;
        const viewportH = typeof window !== 'undefined' ? window.innerHeight : 800;
        const clampedX = Math.max(8, Math.min(event.clientX, viewportW - CONTEXT_MENU_WIDTH - 8));
        const clampedY = Math.max(8, Math.min(event.clientY, viewportH - CONTEXT_MENU_HEIGHT - 8));
        setContextMenu({ x: clampedX, y: clampedY, cell: selection });
    }, []);

    const rowVirtualizer = useVirtualizer({
        count: visibleRows.length,
        getScrollElement: () => scrollContainerRef.current,
        estimateSize: () => RESULT_ROW_ESTIMATE_HEIGHT,
        overscan: 8,
        initialRect: { width: 1200, height: 600 },
        observeElementRect: (instance, cb) => {
            const el = instance.scrollElement;
            if (!el) return;
            const emit = () => {
                const rect = el.getBoundingClientRect();
                cb({
                    width: rect.width > 0 ? Math.round(rect.width) : 1200,
                    height: rect.height > 0 ? Math.round(rect.height) : 600,
                });
            };
            emit();
            if (typeof ResizeObserver === 'undefined') return;
            const observer = new ResizeObserver(emit);
            observer.observe(el);
            return () => observer.disconnect();
        },
    });
    const virtualItems = rowVirtualizer.getVirtualItems();
    const paddingTop = virtualItems.length > 0 ? virtualItems[0].start : 0;
    const paddingBottom = virtualItems.length > 0
        ? Math.max(0, rowVirtualizer.getTotalSize() - virtualItems[virtualItems.length - 1].end)
        : 0;

    const trimmedFilter = filterKeyword.trim();

    return (
        <div
            className="wb-list-shell wb-query-data-grid"
            tabIndex={-1}
            onKeyDown={handleGridKeyDown}
        >
            <div ref={scrollContainerRef} className="wb-list-scroll">
                <table
                    ref={tableRef}
                    className="wb-list-table"
                    aria-label="SQL 查询结果"
                    style={{ width: `${totalColumnsWidth}px` }}
                >
                    <colgroup>
                        <col style={{ width: ROW_NUM_COL_WIDTH }} />
                        {columnMetaList.map(({ colKey, width }) => (
                            <col
                                key={colKey}
                                ref={(el) => {
                                    if (el) {
                                        colRefs.current.set(colKey, el);
                                    } else {
                                        colRefs.current.delete(colKey);
                                    }
                                }}
                                style={{ width: `${width}px` }}
                            />
                        ))}
                    </colgroup>
                    <thead>
                        <tr>
                            <th className="query-row-num-col" aria-label="行号">#</th>
                            {columnMetaList.map(({ column, colKey, isNumeric }) => {
                                const isSorted = sortState?.columnKey === colKey;
                                const ariaSort = isSorted
                                    ? (sortState.direction === 'asc' ? 'ascending' : 'descending')
                                    : 'none';

                                return (
                                    <th
                                        key={colKey}
                                        className={`query-col-header ${isSorted ? 'is-sorted' : ''} ${isNumeric ? 'is-numeric' : ''}`.trim()}
                                        aria-sort={ariaSort}
                                        title="点击按当前页排序"
                                        onClick={() => handleHeaderClick(colKey, column.name)}
                                    >
                                        <div className="th-content">
                                            <div className="th-name-row">
                                                {column.primaryKey ? (
                                                    <KeyRound size={11} className="th-pk-icon" aria-hidden="true" />
                                                ) : null}
                                                <span className="th-name">{column.name}</span>
                                                {isSorted ? (
                                                    sortState.direction === 'asc'
                                                        ? <ArrowUp size={11} className="th-sort-icon" aria-hidden="true" />
                                                        : <ArrowDown size={11} className="th-sort-icon" aria-hidden="true" />
                                                ) : null}
                                            </div>
                                            <span className="th-type">{column.type}</span>
                                        </div>
                                        <span
                                            className="query-col-resizer"
                                            aria-hidden="true"
                                            onMouseDown={(event) => startColumnResize(event, colKey, column)}
                                            onDoubleClick={(event) => handleAutoFitColumn(event, colKey, column)}
                                            onClick={(event) => event.stopPropagation()}
                                        />
                                    </th>
                                );
                            })}
                        </tr>
                    </thead>
                    <tbody>
                        {visibleRows.length === 0 && trimmedFilter ? (
                            <tr className="query-grid-empty-filter-row">
                                <td colSpan={columnMetaList.length + 1}>
                                    <div className="query-grid-empty-filter">
                                        <span>当前页没有匹配 “{trimmedFilter}” 的记录</span>
                                        {onClearFilter ? (
                                            <button
                                                type="button"
                                                className="query-grid-clear-filter-btn"
                                                onClick={onClearFilter}
                                            >
                                                清空筛选
                                            </button>
                                        ) : null}
                                    </div>
                                </td>
                            </tr>
                        ) : (
                            <>
                                {paddingTop > 0 ? (
                                    <tr className="query-grid-spacer-row" aria-hidden="true">
                                        <td
                                            colSpan={columnMetaList.length + 1}
                                            style={{ height: `${paddingTop}px`, padding: 0, border: 0 }}
                                        />
                                    </tr>
                                ) : null}
                                {virtualItems.map((virtualRow) => {
                                    const item = visibleRows[virtualRow.index];
                                    if (!item) return null;
                                    const isActiveRow = activeCell?.rowKey === item.originalIndex;
                                    return (
                                        <QueryResultRow
                                            key={item.originalIndex}
                                            item={item}
                                            columnMetaList={columnMetaList}
                                            isActiveRow={isActiveRow}
                                            activeColKey={isActiveRow ? activeCell?.colKey ?? null : null}
                                            onSelectCell={handleSelectCell}
                                            onInspectCell={handleInspectCell}
                                            onContextMenuCell={openContextMenu}
                                        />
                                    );
                                })}
                                {paddingBottom > 0 ? (
                                    <tr className="query-grid-spacer-row" aria-hidden="true">
                                        <td
                                            colSpan={columnMetaList.length + 1}
                                            style={{ height: `${paddingBottom}px`, padding: 0, border: 0 }}
                                        />
                                    </tr>
                                ) : null}
                            </>
                        )}
                    </tbody>
                </table>
            </div>

            {contextMenu ? (
                <div
                    ref={contextMenuRef}
                    className="query-cell-context-menu"
                    role="menu"
                    aria-label="单元格操作菜单"
                    style={{ top: contextMenu.y, left: contextMenu.x }}
                >
                    <button
                        type="button"
                        role="menuitem"
                        className="query-cell-context-item"
                        onClick={() => {
                            const { rawValue } = contextMenu.cell;
                            const text = rawValue === null || rawValue === undefined ? 'NULL' : formatCellText(rawValue);
                            setContextMenu(null);
                            void copyAndNotify(text, '已复制单元格内容');
                        }}
                    >
                        <Copy size={13} />
                        <span>复制单元格</span>
                    </button>
                    <button
                        type="button"
                        role="menuitem"
                        className="query-cell-context-item"
                        onClick={() => {
                            const tsv = formatRowAsTsv(contextMenu.cell.row, result.columns);
                            setContextMenu(null);
                            void copyAndNotify(tsv, '已复制整行 (TSV)');
                        }}
                    >
                        <FileSpreadsheet size={13} />
                        <span>复制整行 (TSV)</span>
                    </button>
                    <button
                        type="button"
                        role="menuitem"
                        className="query-cell-context-item"
                        onClick={() => {
                            const json = formatRowAsJson(contextMenu.cell.row, result.columns);
                            setContextMenu(null);
                            void copyAndNotify(json, '已复制整行 (JSON)');
                        }}
                    >
                        <FileJson size={13} />
                        <span>复制整行 (JSON)</span>
                    </button>
                    <button
                        type="button"
                        role="menuitem"
                        className="query-cell-context-item"
                        onClick={() => {
                            const colName = contextMenu.cell.colName;
                            setContextMenu(null);
                            void copyAndNotify(colName, '已复制列名');
                        }}
                    >
                        <Copy size={13} />
                        <span>复制列名</span>
                    </button>
                    <div className="query-cell-context-divider" role="separator" />
                    <button
                        type="button"
                        role="menuitem"
                        className="query-cell-context-item"
                        onClick={() => {
                            const target = contextMenu.cell;
                            setContextMenu(null);
                            setInspectedCell(target);
                        }}
                    >
                        <Eye size={13} />
                        <span>查看完整内容</span>
                    </button>
                </div>
            ) : null}

            <CellValueModal
                open={Boolean(inspectedCell)}
                columnName={inspectedCell?.colName ?? ''}
                columnType={inspectedCell?.colType ?? ''}
                rowNumber={inspectedCell?.rowNumber ?? 1}
                rawValue={inspectedCell?.rawValue}
                onClose={() => setInspectedCell(null)}
                onCopied={onCopyFeedback}
            />
        </div>
    );
});

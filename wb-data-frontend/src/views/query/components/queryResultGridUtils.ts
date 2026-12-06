import type { ColumnMetadata } from '../../../api/query';

export interface IndexedResultRow {
    row: Record<string, unknown>;
    originalIndex: number;
    globalRowNumber: number;
}

export interface CellInspectorValue {
    text: string;
    prettyJson: string | null;
    isNull: boolean;
}

const NUMERIC_TYPE_TOKENS = new Set([
    'INT',
    'INTEGER',
    'BIGINT',
    'SMALLINT',
    'TINYINT',
    'MEDIUMINT',
    'DECIMAL',
    'NUMERIC',
    'FLOAT',
    'DOUBLE',
    'REAL',
    'MONEY',
    'SERIAL',
    'BIGSERIAL',
    'SMALLSERIAL',
    'INT8',
    'INT16',
    'INT32',
    'INT64',
    'INT128',
    'INT256',
    'UINT8',
    'UINT16',
    'UINT32',
    'UINT64',
    'UINT128',
    'UINT256',
    'FLOAT32',
    'FLOAT64',
    'NUMBER',
]);

export function formatCellText(rawValue: unknown): string {
    if (typeof rawValue === 'object' && rawValue !== null) {
        try {
            return JSON.stringify(rawValue);
        } catch {
            return String(rawValue);
        }
    }
    return String(rawValue);
}

export function formatCellForInspector(rawValue: unknown): CellInspectorValue {
    if (rawValue === null || rawValue === undefined) {
        return { text: 'NULL', prettyJson: null, isNull: true };
    }

    if (typeof rawValue === 'object') {
        try {
            return {
                text: JSON.stringify(rawValue),
                prettyJson: JSON.stringify(rawValue, null, 2),
                isNull: false,
            };
        } catch {
            return { text: String(rawValue), prettyJson: null, isNull: false };
        }
    }

    const text = String(rawValue);
    const trimmed = text.trim();
    if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
        try {
            const parsed = JSON.parse(trimmed) as unknown;
            if (typeof parsed === 'object' && parsed !== null) {
                return {
                    text,
                    prettyJson: JSON.stringify(parsed, null, 2),
                    isNull: false,
                };
            }
        } catch {
            // 仅在有效 JSON 时启用格式化切换，普通文本保持原样
        }
    }

    return { text, prettyJson: null, isNull: false };
}

export function isNumericColumnType(type?: string): boolean {
    if (!type) return false;
    let normalized = type.trim().toUpperCase();
    // 兼容 ClickHouse Nullable(Decimal(10,2)) / LowCardinality(...) 包装类型
    while (
        normalized.startsWith('NULLABLE(') ||
        normalized.startsWith('LOWCARDINALITY(')
    ) {
        const openIdx = normalized.indexOf('(');
        const closeIdx = normalized.lastIndexOf(')');
        if (openIdx === -1 || closeIdx <= openIdx) break;
        normalized = normalized.slice(openIdx + 1, closeIdx).trim();
    }
    const baseToken = normalized.split(/[\s(]/)[0];
    return NUMERIC_TYPE_TOKENS.has(baseToken);
}

function estimateTextPixelWidth(text: string): number {
    let width = 0;
    for (let i = 0; i < text.length; i++) {
        width += text.charCodeAt(i) > 255 ? 13 : 7.5;
    }
    return width;
}

export function estimateColumnWidth(
    column: ColumnMetadata,
    rows: Record<string, unknown>[],
): number {
    const headerWidth = Math.max(
        estimateTextPixelWidth(column.name) + (column.primaryKey ? 22 : 0),
        estimateTextPixelWidth(column.type) * 0.85,
    );
    let maxContentWidth = headerWidth;
    const sampleLimit = Math.min(rows.length, 30);
    for (let i = 0; i < sampleLimit; i++) {
        const raw = rows[i]?.[column.name];
        const cellText = raw === null || raw === undefined ? 'NULL' : formatCellText(raw);
        const cappedText = cellText.length > 80 ? cellText.slice(0, 80) : cellText;
        maxContentWidth = Math.max(maxContentWidth, estimateTextPixelWidth(cappedText));
    }
    return Math.min(320, Math.max(96, Math.ceil(maxContentWidth + 30)));
}

export function measureAutoFitColumnWidth(
    column: ColumnMetadata,
    rows: Record<string, unknown>[],
): number {
    let maxWidth = Math.max(
        estimateTextPixelWidth(column.name) + (column.primaryKey ? 22 : 0),
        estimateTextPixelWidth(column.type) * 0.85,
    );
    for (const row of rows) {
        const raw = row?.[column.name];
        const cellText = raw === null || raw === undefined ? 'NULL' : formatCellText(raw);
        const cappedText = cellText.length > 120 ? cellText.slice(0, 120) : cellText;
        maxWidth = Math.max(maxWidth, estimateTextPixelWidth(cappedText));
    }
    return Math.min(560, Math.max(80, Math.ceil(maxWidth + 32)));
}

function toFiniteNumber(raw: unknown): number | null {
    if (typeof raw === 'number') {
        return Number.isFinite(raw) ? raw : null;
    }
    if (typeof raw === 'string') {
        const trimmed = raw.trim();
        if (!trimmed) return null;
        const parsed = Number(trimmed);
        return Number.isFinite(parsed) ? parsed : null;
    }
    return null;
}

const NATURAL_COLLATOR = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });

export function sortResultRows(
    rows: IndexedResultRow[],
    columnName: string,
    direction: 'asc' | 'desc',
): IndexedResultRow[] {
    const copy = rows.slice();
    const factor = direction === 'asc' ? 1 : -1;
    copy.sort((a, b) => {
        const rawA = a.row[columnName];
        const rawB = b.row[columnName];
        const aNull = rawA === null || rawA === undefined;
        const bNull = rawB === null || rawB === undefined;
        if (aNull && bNull) return a.originalIndex - b.originalIndex;
        if (aNull) return 1;
        if (bNull) return -1;

        const numA = toFiniteNumber(rawA);
        const numB = toFiniteNumber(rawB);
        if (numA !== null && numB !== null) {
            if (numA !== numB) {
                return (numA - numB) * factor;
            }
            return a.originalIndex - b.originalIndex;
        }
        if (numA !== null) return -1 * factor;
        if (numB !== null) return 1 * factor;

        const textA = formatCellText(rawA);
        const textB = formatCellText(rawB);
        const cmp = NATURAL_COLLATOR.compare(textA, textB);
        if (cmp !== 0) {
            return cmp * factor;
        }
        return a.originalIndex - b.originalIndex;
    });
    return copy;
}

export function filterResultRows(
    rows: IndexedResultRow[],
    columns: ColumnMetadata[],
    keyword: string,
): IndexedResultRow[] {
    const trimmed = keyword.trim().toLowerCase();
    if (!trimmed) {
        return rows;
    }
    const seenColumnNames = new Set<string>();
    const uniqueColumnNames: string[] = [];
    for (const col of columns) {
        if (!seenColumnNames.has(col.name)) {
            seenColumnNames.add(col.name);
            uniqueColumnNames.push(col.name);
        }
    }
    return rows.filter((item) =>
        uniqueColumnNames.some((colName) => {
            const raw = item.row[colName];
            const text = raw === null || raw === undefined ? 'null' : formatCellText(raw).toLowerCase();
            return text.includes(trimmed);
        }),
    );
}

export function formatRowAsTsv(row: Record<string, unknown>, columns: ColumnMetadata[]): string {
    return columns
        .map((column) => {
            const raw = row[column.name];
            if (raw === null || raw === undefined) return '';
            return formatCellText(raw).replace(/[\t\r\n]+/g, ' ');
        })
        .join('\t');
}

export function formatRowAsJson(row: Record<string, unknown>, columns: ColumnMetadata[]): string {
    const obj: Record<string, unknown> = {};
    const usedKeys = new Set<string>();
    for (const column of columns) {
        let uniqueKey = column.name;
        if (usedKeys.has(uniqueKey)) {
            let suffix = 2;
            while (usedKeys.has(`${column.name}_${suffix}`)) {
                suffix += 1;
            }
            uniqueKey = `${column.name}_${suffix}`;
        }
        usedKeys.add(uniqueKey);
        obj[uniqueKey] = row[column.name] ?? null;
    }
    return JSON.stringify(obj, null, 2);
}

export async function copyTextToClipboard(text: string): Promise<boolean> {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
        try {
            await navigator.clipboard.writeText(text);
            return true;
        } catch {
            // 回退到传统 textarea 复制方式
        }
    }
    if (typeof document === 'undefined') {
        return false;
    }
    const textarea = document.createElement('textarea');
    textarea.value = text;
    textarea.setAttribute('readonly', '');
    textarea.style.position = 'fixed';
    textarea.style.top = '-9999px';
    textarea.style.left = '-9999px';
    document.body.appendChild(textarea);
    textarea.select();
    let copied = false;
    try {
        copied = document.execCommand('copy');
    } catch {
        copied = false;
    } finally {
        document.body.removeChild(textarea);
    }
    return copied;
}

import { useEffect, useMemo, useRef, useState } from 'react';
import { Braces, Check, Copy, WrapText, X } from 'lucide-react';
import { copyTextToClipboard, formatCellForInspector } from './queryResultGridUtils';

export interface CellValueModalProps {
    open: boolean;
    columnName: string;
    columnType: string;
    rowNumber: number;
    rawValue: unknown;
    onClose: () => void;
    onCopied?: (label: string) => void;
}

export function CellValueModal({
    open,
    columnName,
    columnType,
    rowNumber,
    rawValue,
    onClose,
    onCopied,
}: CellValueModalProps) {
    const inspected = useMemo(() => formatCellForInspector(rawValue), [rawValue]);
    const [formatJson, setFormatJson] = useState(true);
    const [wordWrap, setWordWrap] = useState(true);
    const [copied, setCopied] = useState(false);
    const copiedTimerRef = useRef<number | null>(null);

    useEffect(() => {
        if (!open) return;
        setFormatJson(Boolean(inspected.prettyJson));
        setWordWrap(true);
        setCopied(false);
    }, [open, inspected.prettyJson, rawValue, columnName, rowNumber]);

    useEffect(() => {
        return () => {
            if (copiedTimerRef.current !== null) {
                window.clearTimeout(copiedTimerRef.current);
            }
        };
    }, []);

    useEffect(() => {
        if (!open) return;
        const handleKeyDown = (event: KeyboardEvent) => {
            if (event.key === 'Escape') {
                event.stopPropagation();
                onClose();
            }
        };
        document.addEventListener('keydown', handleKeyDown);
        return () => document.removeEventListener('keydown', handleKeyDown);
    }, [open, onClose]);

    if (!open) {
        return null;
    }

    const displayContent = inspected.isNull
        ? 'NULL'
        : (formatJson && inspected.prettyJson ? inspected.prettyJson : inspected.text);

    const handleCopy = async () => {
        const ok = await copyTextToClipboard(displayContent);
        if (ok) {
            setCopied(true);
            onCopied?.('已复制单元格内容');
            if (copiedTimerRef.current !== null) {
                window.clearTimeout(copiedTimerRef.current);
            }
            copiedTimerRef.current = window.setTimeout(() => {
                setCopied(false);
                copiedTimerRef.current = null;
            }, 1500);
        }
    };

    return (
        <div
            className="query-cell-modal-backdrop"
            onClick={(event) => {
                if (event.target === event.currentTarget) {
                    onClose();
                }
            }}
        >
            <div
                className="query-cell-modal"
                role="dialog"
                aria-modal="true"
                aria-label="单元格完整内容"
            >
                <div className="query-cell-modal-header">
                    <div className="query-cell-modal-title">
                        <span className="query-cell-modal-col">{columnName}</span>
                        {columnType ? <span className="query-cell-modal-type">{columnType}</span> : null}
                        <span className="query-cell-modal-row">#{rowNumber}</span>
                    </div>
                    <button
                        type="button"
                        className="query-cell-modal-close"
                        aria-label="关闭"
                        onClick={onClose}
                    >
                        <X size={15} />
                    </button>
                </div>
                <div className="query-cell-modal-toolbar">
                    <div className="query-cell-modal-toggles">
                        {inspected.prettyJson ? (
                            <button
                                type="button"
                                className={`query-cell-modal-btn ${formatJson ? 'is-active' : ''}`.trim()}
                                onClick={() => setFormatJson((prev) => !prev)}
                            >
                                <Braces size={13} />
                                <span>{formatJson ? '格式化 JSON' : '原始文本'}</span>
                            </button>
                        ) : null}
                        <button
                            type="button"
                            className={`query-cell-modal-btn ${wordWrap ? 'is-active' : ''}`.trim()}
                            onClick={() => setWordWrap((prev) => !prev)}
                        >
                            <WrapText size={13} />
                            <span>自动换行</span>
                        </button>
                    </div>
                    <button
                        type="button"
                        className="query-cell-modal-btn is-primary"
                        onClick={() => void handleCopy()}
                    >
                        {copied ? <Check size={13} /> : <Copy size={13} />}
                        <span>{copied ? '已复制' : '复制'}</span>
                    </button>
                </div>
                <div className="query-cell-modal-body">
                    {inspected.isNull ? (
                        <span className="query-cell-null is-large">NULL</span>
                    ) : (
                        <pre className={`query-cell-modal-pre ${wordWrap ? 'is-wrap' : 'is-nowrap'}`.trim()}>
                            {displayContent}
                        </pre>
                    )}
                </div>
            </div>
        </div>
    );
}

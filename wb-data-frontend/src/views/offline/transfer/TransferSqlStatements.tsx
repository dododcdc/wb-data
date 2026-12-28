import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { ChevronDown, ChevronRight, Plus, Trash2 } from 'lucide-react';

import { MAX_TRANSFER_SQL_STATEMENTS } from './transferTypes';

export function SqlStatements({
    label,
    statements,
    help,
    readOnly = false,
    onChange,
}: {
    label: string;
    statements?: string[] | null;
    help: string;
    readOnly?: boolean;
    onChange: (statements: string[]) => void;
}) {
    const id = useId();
    const [expanded, setExpanded] = useState(false);
    const inputsRef = useRef<Array<HTMLTextAreaElement | null>>([]);
    const addButtonRef = useRef<HTMLButtonElement>(null);
    const focusIndexRef = useRef<number | null>(null);
    // 后端可能返回 null 列表，这里统一收敛成干净的数组，渲染与回写都不再触碰 null
    const items = useMemo<string[]>(() => (Array.isArray(statements) ? statements : []), [statements]);
    const overLimit = !readOnly && items.length > MAX_TRANSFER_SQL_STATEMENTS;
    const hasEmpty = !readOnly && items.some((sql) => !sql.trim());

    useEffect(() => {
        const index = focusIndexRef.current;
        if (index === null) return;
        if (index < 0) addButtonRef.current?.focus();
        else inputsRef.current[index]?.focus();
        focusIndexRef.current = null;
    }, [items]);

    return (
        <div className="transfer-node-sql-group">
            <button
                type="button"
                className="transfer-node-sql-toggle"
                aria-expanded={expanded}
                aria-controls={`${id}-content`}
                onClick={() => setExpanded((current) => !current)}
            >
                {expanded ? <ChevronDown size={14} aria-hidden="true" /> : <ChevronRight size={14} aria-hidden="true" />}
                <span>{label}</span>
                <span className="transfer-node-sql-count">
                    {readOnly ? `${items.length} 条` : `${items.length}/${MAX_TRANSFER_SQL_STATEMENTS}`}
                </span>
                {(overLimit || hasEmpty) && (
                    <span className="transfer-node-filter-error">{overLimit ? '超出上限，请删除多余项' : '有空项，请填写或删除'}</span>
                )}
            </button>
            <div id={`${id}-content`} className="transfer-node-sql-content" hidden={!expanded}>
                {!readOnly && <p id={`${id}-help`} className="transfer-node-field-help">{help}</p>}
                {readOnly && items.length === 0 ? (
                    <p className="transfer-node-field-help">未配置{label}</p>
                ) : null}
                {items.map((sql, index) => {
                    const invalid = !readOnly && !sql.trim();
                    const inputId = `${id}-${index}`;
                    return (
                        <div className="transfer-node-field transfer-node-sql-item" key={index}>
                            <div className="transfer-node-sql-item-heading">
                                <label htmlFor={inputId}>{label} 第 {index + 1} 条</label>
                                {!readOnly && (
                                    <button
                                        type="button"
                                        className="transfer-node-sql-action"
                                        aria-label={`删除${label}第 ${index + 1} 条`}
                                        onClick={() => {
                                            focusIndexRef.current = Math.min(index, items.length - 2);
                                            onChange(items.filter((_, itemIndex) => itemIndex !== index));
                                        }}
                                    >
                                        <Trash2 size={14} aria-hidden="true" />
                                        删除
                                    </button>
                                )}
                            </div>
                            <textarea
                                id={inputId}
                                ref={(element) => { inputsRef.current[index] = element; }}
                                rows={3}
                                value={sql}
                                readOnly={readOnly}
                                spellCheck={false}
                                aria-invalid={invalid}
                                aria-describedby={`${id}-help${invalid ? ` ${inputId}-error` : ''}`}
                                onChange={(event) => {
                                    if (readOnly) return;
                                    onChange(items.map(
                                        (statement, itemIndex) => itemIndex === index ? event.target.value : statement,
                                    ));
                                }}
                            />
                            {invalid && (
                                <span id={`${inputId}-error`} className="transfer-node-filter-error">请输入 SQL 或删除此项</span>
                            )}
                        </div>
                    );
                })}
                {!readOnly && (
                    <button
                        ref={addButtonRef}
                        type="button"
                        className="transfer-node-sql-action"
                        disabled={items.length >= MAX_TRANSFER_SQL_STATEMENTS}
                        onClick={() => {
                            focusIndexRef.current = items.length;
                            onChange([...items, '']);
                        }}
                    >
                        <Plus size={14} aria-hidden="true" />
                        添加{label}
                    </button>
                )}
            </div>
        </div>
    );
}

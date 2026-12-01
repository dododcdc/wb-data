/**
 * Monaco SQL 实时语法诊断控制器（防抖 + Worker 异步校验 + 版本号防过期）
 */

import type * as Monaco from 'monaco-editor';
import { sqlAnalysisClient } from './sqlAnalysisClient';
import { supportsStrictSyntaxDiagnostics, type SqlAnalysisDialect } from './sqlDialect';
import type { SqlSyntaxError } from './sqlParserCore';

export const SQL_DIAGNOSTICS_OWNER = 'wb-sql-diagnostics';
const DEFAULT_DIAGNOSTICS_DEBOUNCE_MS = 400;

export interface SqlDiagnosticsOptions {
    getDialect: () => SqlAnalysisDialect;
    validate?: (sql: string, dialect: SqlAnalysisDialect) => Promise<SqlSyntaxError[]>;
    debounceMs?: number;
}

export interface SqlDiagnosticsHandle {
    revalidate: () => void;
    dispose: () => void;
}

export function attachSqlDiagnostics(
    monaco: typeof Monaco,
    editor: Monaco.editor.IStandaloneCodeEditor,
    options: SqlDiagnosticsOptions,
): SqlDiagnosticsHandle {
    const validateFn = options.validate ?? sqlAnalysisClient.validate.bind(sqlAnalysisClient);
    const debounceMs = options.debounceMs ?? DEFAULT_DIAGNOSTICS_DEBOUNCE_MS;

    let timerId: number | null = null;
    let disposed = false;
    let validationSeq = 0;

    const clearMarkers = () => {
        const model = editor.getModel?.();
        if (model && monaco?.editor?.setModelMarkers) {
            monaco.editor.setModelMarkers(model, SQL_DIAGNOSTICS_OWNER, []);
        }
    };

    const runValidation = async () => {
        if (disposed) return;
        const model = editor.getModel?.();
        if (!model) return;

        const dialect = options.getDialect();
        const sql = model.getValue();
        if (!supportsStrictSyntaxDiagnostics(dialect) || !sql.trim()) {
            clearMarkers();
            return;
        }

        const capturedVersion = model.getVersionId?.() ?? 0;
        const currentSeq = ++validationSeq;

        try {
            const errors = await validateFn(sql, dialect);
            if (disposed || currentSeq !== validationSeq) {
                return;
            }
            const latestModel = editor.getModel?.();
            if (!latestModel) return;
            const latestVersion = latestModel.getVersionId?.() ?? 0;
            if (latestVersion !== capturedVersion) {
                return;
            }

            const markers: Monaco.editor.IMarkerData[] = errors.map((err) => ({
                severity: monaco.MarkerSeverity.Error,
                startLineNumber: err.startLine,
                startColumn: err.startColumn,
                endLineNumber: err.endLine,
                endColumn: err.endColumn,
                message: err.message,
                source: 'SQL',
            }));

            monaco.editor.setModelMarkers?.(latestModel, SQL_DIAGNOSTICS_OWNER, markers);
        } catch {
            // 校验异常时静默忽略，不阻塞编辑
        }
    };

    const scheduleValidation = () => {
        if (disposed) return;
        if (timerId !== null) {
            window.clearTimeout(timerId);
        }
        timerId = window.setTimeout(() => {
            timerId = null;
            void runValidation();
        }, debounceMs);
    };

    const contentSubscription = editor.onDidChangeModelContent?.(() => {
        scheduleValidation();
    });

    // 初次挂载执行一次校验
    scheduleValidation();

    return {
        revalidate: () => {
            scheduleValidation();
        },
        dispose: () => {
            disposed = true;
            if (timerId !== null) {
                window.clearTimeout(timerId);
                timerId = null;
            }
            contentSubscription?.dispose();
            clearMarkers();
        },
    };
}

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type * as Monaco from 'monaco-editor';
import { attachSqlDiagnostics, SQL_DIAGNOSTICS_OWNER } from './sqlDiagnosticsController';
import type { SqlAnalysisDialect } from './sqlDialect';

function createFakeDiagnosticsEnv(initialSql = 'SELECT * FROM users') {
    let currentSql = initialSql;
    let versionId = 1;
    let changeListener: (() => void) | null = null;
    const setModelMarkers = vi.fn();

    const model = {
        getValue: () => currentSql,
        getVersionId: () => versionId,
    } as unknown as Monaco.editor.ITextModel;

    const editor = {
        getModel: () => model,
        onDidChangeModelContent: vi.fn((cb: () => void) => {
            changeListener = cb;
            return { dispose: vi.fn() };
        }),
    } as unknown as Monaco.editor.IStandaloneCodeEditor;

    const monaco = {
        MarkerSeverity: { Error: 8 },
        editor: { setModelMarkers },
    } as unknown as typeof Monaco;

    return {
        monaco,
        editor,
        setModelMarkers,
        updateSql: (nextSql: string) => {
            currentSql = nextSql;
            versionId += 1;
            changeListener?.();
        },
        bumpVersionOnly: () => {
            versionId += 1;
        },
    };
}

describe('attachSqlDiagnostics', () => {
    beforeEach(() => {
        vi.useFakeTimers();
    });

    afterEach(() => {
        vi.useRealTimers();
    });

    it('debounces validation, sets Monaco error markers, and clears markers on dispose', async () => {
        const env = createFakeDiagnosticsEnv('SELECT * FROMM users');
        const validate = vi.fn(async () => [
            { startLine: 1, startColumn: 10, endLine: 1, endColumn: 15, message: '语法错误' },
        ]);

        const handle = attachSqlDiagnostics(env.monaco, env.editor, {
            getDialect: () => 'mysql',
            validate,
            debounceMs: 300,
        });

        await vi.advanceTimersByTimeAsync(350);

        expect(validate).toHaveBeenCalledTimes(1);
        expect(env.setModelMarkers).toHaveBeenLastCalledWith(
            expect.anything(),
            SQL_DIAGNOSTICS_OWNER,
            [
                expect.objectContaining({
                    severity: 8,
                    startLineNumber: 1,
                    startColumn: 10,
                    message: '语法错误',
                }),
            ],
        );

        handle.dispose();
        expect(env.setModelMarkers).toHaveBeenLastCalledWith(expect.anything(), SQL_DIAGNOSTICS_OWNER, []);
    });

    it('drops stale validation responses and clears markers for ClickHouse', async () => {
        const env = createFakeDiagnosticsEnv('SELECT * FROMM users');
        let dialect: SqlAnalysisDialect = 'mysql';
        const deferred: {
            resolve?: (errors: Array<{
                startLine: number;
                startColumn: number;
                endLine: number;
                endColumn: number;
                message: string;
            }>) => void;
        } = {};

        const validate = vi.fn(
            () =>
                new Promise<Array<{
                    startLine: number;
                    startColumn: number;
                    endLine: number;
                    endColumn: number;
                    message: string;
                }>>((resolve) => {
                    deferred.resolve = resolve;
                }),
        );

        const handle = attachSqlDiagnostics(env.monaco, env.editor, {
            getDialect: () => dialect,
            validate,
            debounceMs: 200,
        });

        await vi.advanceTimersByTimeAsync(250);
        expect(validate).toHaveBeenCalledTimes(1);

        // 在异步校验返回前版本号已更新，旧结果应被丢弃
        env.bumpVersionOnly();
        deferred.resolve?.([{ startLine: 1, startColumn: 1, endLine: 1, endColumn: 6, message: 'stale' }]);
        await Promise.resolve();
        expect(env.setModelMarkers).not.toHaveBeenCalled();

        // 切换为 ClickHouse 后应清空已有 markers 且跳过校验
        dialect = 'clickhouse';
        handle.revalidate();
        await vi.advanceTimersByTimeAsync(250);
        expect(validate).toHaveBeenCalledTimes(1);
        expect(env.setModelMarkers).toHaveBeenLastCalledWith(expect.anything(), SQL_DIAGNOSTICS_OWNER, []);

        handle.dispose();
    });
});

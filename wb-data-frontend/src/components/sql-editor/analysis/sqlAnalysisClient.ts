/**
 * 主线程与 SQL Parser Web Worker 的通信客户端（带超时与优雅降级）
 */

import type { SqlAnalysisDialect } from './sqlDialect';
import type { SqlParserSuggestion, SqlSyntaxError } from './sqlParserCore';
import type { SqlParserWorkerRequest, SqlParserWorkerResponse } from './sqlParserWorker';

const SUGGEST_TIMEOUT_MS = 1200;
const VALIDATE_TIMEOUT_MS = 2500;

interface PendingRequest {
    resolve: (value: unknown) => void;
    timerId: number;
}

type SqlParserWorkerPayload =
    | {
        type: 'validate';
        sql: string;
        dialect: SqlAnalysisDialect;
    }
    | {
        type: 'suggest';
        sql: string;
        lineNumber: number;
        column: number;
        dialect: SqlAnalysisDialect;
    };

class SqlAnalysisClient {
    private worker: Worker | null = null;
    private workerUnavailable = false;
    private nextId = 1;
    private pending = new Map<number, PendingRequest>();

    private ensureWorker(): Worker | null {
        if (this.worker) return this.worker;
        if (this.workerUnavailable || typeof Worker === 'undefined') {
            return null;
        }

        try {
            const worker = new Worker(new URL('./sqlParserWorker.ts', import.meta.url), {
                type: 'module',
            });
            worker.onmessage = (event: MessageEvent<SqlParserWorkerResponse>) => {
                const res = event.data;
                const entry = this.pending.get(res.id);
                if (!entry) return;
                this.pending.delete(res.id);
                window.clearTimeout(entry.timerId);
                entry.resolve(res.ok ? res.data : null);
            };
            worker.onerror = () => {
                this.workerUnavailable = true;
                this.flushPendingWithNull();
                worker.terminate();
                this.worker = null;
            };
            this.worker = worker;
            return worker;
        } catch {
            this.workerUnavailable = true;
            return null;
        }
    }

    private flushPendingWithNull() {
        for (const [id, entry] of this.pending.entries()) {
            window.clearTimeout(entry.timerId);
            entry.resolve(null);
            this.pending.delete(id);
        }
    }

    private postRequest<T>(
        payload: SqlParserWorkerPayload,
        timeoutMs: number,
        fallback: T,
    ): Promise<T> {
        const worker = this.ensureWorker();
        if (!worker) {
            return Promise.resolve(fallback);
        }

        const id = this.nextId++;
        return new Promise<T>((resolve) => {
            const timerId = window.setTimeout(() => {
                this.pending.delete(id);
                resolve(fallback);
            }, timeoutMs);

            this.pending.set(id, {
                resolve: (value) => resolve((value as T | null) ?? fallback),
                timerId,
            });

            worker.postMessage({ ...payload, id } as SqlParserWorkerRequest);
        });
    }

    validate(sql: string, dialect: SqlAnalysisDialect): Promise<SqlSyntaxError[]> {
        return this.postRequest<SqlSyntaxError[]>(
            { type: 'validate', sql, dialect },
            VALIDATE_TIMEOUT_MS,
            [],
        );
    }

    suggest(
        sql: string,
        lineNumber: number,
        column: number,
        dialect: SqlAnalysisDialect,
    ): Promise<SqlParserSuggestion> {
        return this.postRequest<SqlParserSuggestion>(
            { type: 'suggest', sql, lineNumber, column, dialect },
            SUGGEST_TIMEOUT_MS,
            { entityTypes: [], keywords: [] },
        );
    }
}

export const sqlAnalysisClient = new SqlAnalysisClient();

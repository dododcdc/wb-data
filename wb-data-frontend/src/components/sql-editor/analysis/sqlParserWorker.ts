/// <reference lib="webworker" />

import type { SqlAnalysisDialect } from './sqlDialect';
import { suggestSqlWithParser, validateSqlWithParser } from './sqlParserCore';

export type SqlParserWorkerRequest =
    | {
        id: number;
        type: 'validate';
        sql: string;
        dialect: SqlAnalysisDialect;
    }
    | {
        id: number;
        type: 'suggest';
        sql: string;
        lineNumber: number;
        column: number;
        dialect: SqlAnalysisDialect;
    };

export type SqlParserWorkerResponse =
    | {
        id: number;
        ok: true;
        data: unknown;
    }
    | {
        id: number;
        ok: false;
        error: string;
    };

self.onmessage = async (event: MessageEvent<SqlParserWorkerRequest>) => {
    const req = event.data;
    try {
        if (req.type === 'validate') {
            const errors = await validateSqlWithParser(req.sql, req.dialect);
            self.postMessage({ id: req.id, ok: true, data: errors } satisfies SqlParserWorkerResponse);
            return;
        }
        const suggestions = await suggestSqlWithParser(req.sql, req.lineNumber, req.column, req.dialect);
        self.postMessage({ id: req.id, ok: true, data: suggestions } satisfies SqlParserWorkerResponse);
    } catch (error) {
        const message = error instanceof Error ? error.message : 'SQL parser worker error';
        self.postMessage({ id: req.id, ok: false, error: message } satisfies SqlParserWorkerResponse);
    }
};

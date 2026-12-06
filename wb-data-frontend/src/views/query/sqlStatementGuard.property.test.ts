import * as fc from 'fast-check';
import { describe, expect, it } from 'vitest';

import { detectHighRiskSql, extractStatementAtCursor } from './sqlStatementGuard';

describe('sqlStatementGuard properties', () => {
    it('extractStatementAtCursor never throws on arbitrary buffers and cursor offsets', () => {
        fc.assert(
            fc.property(
                fc.string({ maxLength: 120 }),
                fc.integer({ min: -50, max: 150 }),
                fc.constantFrom(undefined, 'MYSQL', 'POSTGRESQL', 'CLICKHOUSE'),
                (sql, offset, dialect) => {
                    const extracted = extractStatementAtCursor(sql, offset, dialect);
                    expect(typeof extracted).toBe('string');
                },
            ),
            { numRuns: 250 },
        );
    });

    it('preserves PostgreSQL #> JSON operators and $tag$...$tag$ dollar-quoted blocks across statement splits', () => {
        fc.assert(
            fc.property(
                fc.constantFrom('$$', '$fn$', '$body$'),
                fc.constantFrom('SELECT 1; SELECT 2', 'BEGIN; RETURN 1; END'),
                (tag, body) => {
                    const dollarSql = `CREATE FUNCTION f() RETURNS void AS ${tag} ${body}; ${tag}; SELECT 99`;
                    const first = extractStatementAtCursor(dollarSql, dollarSql.indexOf(body), 'POSTGRESQL');
                    expect(first).toContain(body);
                    expect(first).not.toContain('SELECT 99');

                    const pgJsonSql = "SELECT doc #> '{a,b}' FROM events; SELECT 2";
                    expect(extractStatementAtCursor(pgJsonSql, 5, 'POSTGRESQL')).toBe("SELECT doc #> '{a,b}' FROM events");
                    expect(extractStatementAtCursor(pgJsonSql, pgJsonSql.indexOf('SELECT 2'), 'POSTGRESQL')).toBe('SELECT 2');
                },
            ),
            { numRuns: 50 },
        );
    });

    it('detectHighRiskSql catches unguarded DELETE/UPDATE even after WITH CTEs, but allows WHERE clauses', () => {
        fc.assert(
            fc.property(
                fc.constantFrom('DELETE FROM orders', 'UPDATE orders SET x = 1'),
                fc.constantFrom('t AS (SELECT id FROM src WHERE id = 1)', 't AS (SELECT 1)'),
                fc.boolean(),
                (dml, cte, hasWhere) => {
                    const sql = `WITH ${cte} ${dml}${hasWhere ? ' WHERE id IN (SELECT id FROM t)' : ''}`;
                    const risk = detectHighRiskSql(sql, 'POSTGRESQL');
                    if (hasWhere) {
                        expect(risk).toBeNull();
                    } else {
                        expect(risk).not.toBeNull();
                        expect(risk?.kind).toBe(dml.startsWith('DELETE') ? 'DELETE_NO_WHERE' : 'UPDATE_NO_WHERE');
                    }
                },
            ),
            { numRuns: 60 },
        );
    });
});

import { describe, expect, it } from 'vitest';
import { suggestSqlWithParser, validateSqlWithParser } from './sqlParserCore';

describe('sqlParserCore (dt-sql-parser integration)', () => {
    it('validates MySQL, PostgreSQL, and HiveSQL and sanitizes offline ^[param] tokens cleanly', async () => {
        expect(
            await validateSqlWithParser("SELECT id, name FROM ods.orders WHERE dt = '^[bizdate]' AND batch = ^[batch_id];", 'mysql'),
        ).toEqual([]);

        expect(
            await validateSqlWithParser('SELECT id, payload::jsonb FROM dwd.events WHERE limit_cnt = ^[cnt];', 'postgresql'),
        ).toEqual([]);

        expect(
            await validateSqlWithParser("INSERT OVERWRITE TABLE dwd.orders PARTITION (dt='^[bizdate]') SELECT id FROM ods.orders;", 'hive'),
        ).toEqual([]);

        const errors = await validateSqlWithParser('SELECT id FROMM users;', 'mysql');
        expect(errors.length).toBeGreaterThan(0);
        expect(errors[0].startLine).toBe(1);
        expect(errors[0].startColumn).toBeGreaterThan(1);
    }, 15_000);

    it('skips strict syntax diagnostics for ClickHouse and generic dialects', async () => {
        const clickhouseSql = 'SELECT uniqExact(user_id) FROM events PREWHERE dt = today() FINAL';
        expect(await validateSqlWithParser(clickhouseSql, 'clickhouse')).toEqual([]);
        expect(await validateSqlWithParser('SELECT * FROMM t', 'generic')).toEqual([]);
    });

    it('returns AST entity context and valid keywords at caret position', async () => {
        const fromSql = 'SELECT id FROM ';
        const fromSuggestion = await suggestSqlWithParser(fromSql, 1, fromSql.length + 1, 'mysql');
        expect(fromSuggestion.entityTypes.some((type) => type.toLowerCase() === 'table')).toBe(true);

        const selectSql = 'SELECT id FROM users ';
        const clauseSuggestion = await suggestSqlWithParser(selectSql, 1, selectSql.length + 1, 'mysql');
        expect(clauseSuggestion.keywords).toContain('WHERE');
        expect(clauseSuggestion.keywords).toContain('JOIN');
    });
});

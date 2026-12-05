import { describe, expect, it } from 'vitest';
import {
    getCurrentStatement,
    getCursorLexState,
    getDdlClauseKeywords,
    isCreateRelationContext,
    isDatabaseContext,
    isDdlExistenceContinuation,
    isExpressionClauseContext,
    isRelationContext,
    isSelectListContext,
    parseDotQualifier,
    parseParameterTrigger,
    parseSqlSourceTables,
} from './sqlContextParser';

describe('sqlContextParser', () => {
    it('splits statements by semicolon while ignoring semicolons in strings and comments', () => {
        const sql = [
            "SELECT ';' AS semi -- comment ; ignored",
            'FROM users;',
            '/* block ; comment */',
            'SELECT * FROM orders',
        ].join('\n');

        const firstOffset = sql.indexOf('FROM users') + 4;
        const firstStmt = getCurrentStatement(sql, firstOffset);
        expect(firstStmt.text).toContain("SELECT ';' AS semi");
        expect(firstStmt.text).not.toContain('SELECT * FROM orders');

        const secondOffset = sql.indexOf('orders') + 2;
        const secondStmt = getCurrentStatement(sql, secondOffset);
        expect(secondStmt.text).toContain('SELECT * FROM orders');
        expect(secondStmt.text).not.toContain('FROM users');
    });

    it('detects comment, single_quote, and code lex states', () => {
        expect(getCursorLexState('SELECT * FROM users -- writing ')).toBe('comment');
        expect(getCursorLexState('SELECT * /* inside block ')).toBe('comment');
        expect(getCursorLexState("SELECT * FROM users WHERE dt = '2026")).toBe('single_quote');
        expect(getCursorLexState("SELECT * FROM users WHERE dt = '2026' AND ")).toBe('code');
        expect(getCursorLexState('SELECT `user')).toBe('code');
    });

    it('parses offline parameter triggers with and without brackets', () => {
        expect(parseParameterTrigger('WHERE dt = ^', '')).toEqual({
            triggerLength: 1,
            prefix: '',
            hasOpenBracket: false,
            consumeClosingBracket: false,
        });

        expect(parseParameterTrigger("WHERE dt = '^[biz", "']")).toEqual({
            triggerLength: 5,
            prefix: 'biz',
            hasOpenBracket: true,
            consumeClosingBracket: false,
        });

        expect(parseParameterTrigger("WHERE dt = '^[biz", "]")).toEqual({
            triggerLength: 5,
            prefix: 'biz',
            hasOpenBracket: true,
            consumeClosingBracket: true,
        });

        expect(parseParameterTrigger('WHERE dt = biz', '')).toBeNull();
    });

    it('parses dot qualifiers including quoted identifiers and skips numeric decimals', () => {
        expect(parseDotQualifier('SELECT u.')).toEqual({ parts: ['u'], currentPrefix: '' });
        expect(parseDotQualifier('SELECT u.na')).toEqual({ parts: ['u'], currentPrefix: 'na' });
        expect(parseDotQualifier('FROM `ods`.`orders`.co')).toEqual({
            parts: ['ods', 'orders'],
            currentPrefix: 'co',
        });
        expect(parseDotQualifier('WHERE price > 12.')).toBeNull();
    });

    it('extracts source tables and aliases while ignoring comments and strings', () => {
        const sql = [
            '-- FROM fake_comment_table',
            "SELECT 'FROM fake_string_table', a.id, b.total",
            'FROM ods.users AS u',
            'LEFT JOIN dw.orders o ON u.id = o.user_id',
            'WHERE o.status = 1',
        ].join('\n');

        expect(parseSqlSourceTables(sql)).toEqual([
            { databaseName: 'ods', tableName: 'users', alias: 'u' },
            { databaseName: 'dw', tableName: 'orders', alias: 'o' },
        ]);
    });

    it('detects select list, expression, relation, and database contexts', () => {
        const selectSql = '-- lead comment\nSELECT  FROM users';
        expect(isSelectListContext(selectSql, '-- lead comment\nSELECT ')).toBe(true);
        expect(isSelectListContext(selectSql, selectSql)).toBe(false);

        expect(isExpressionClauseContext('SELECT * FROM users WHERE ')).toBe(true);
        expect(isExpressionClauseContext('SELECT * FROM users WHERE id = 1 AND ')).toBe(true);
        expect(isExpressionClauseContext('SELECT * FROM users GROUP BY id, ')).toBe(true);

        expect(isRelationContext('SELECT * FROM ')).toBe(true);
        expect(isRelationContext('INSERT OVERWRITE TABLE ')).toBe(true);
        expect(isRelationContext('SELECT * FROM t1, ')).toBe(true);

        expect(isDatabaseContext('USE ')).toBe(true);
        expect(isDatabaseContext('SHOW TABLES IN ')).toBe(true);
        expect(isDatabaseContext('CREATE DATABASE IF NOT EXISTS ')).toBe(true);
        expect(isDatabaseContext('DROP SCHEMA IF EXISTS ')).toBe(true);
        expect(isRelationContext('DROP TABLE IF EXISTS ')).toBe(true);
        expect(isRelationContext('DROP VIEW i')).toBe(true);
    });

    it('detects DDL existence-guard keywords and CREATE relation contexts', () => {
        expect(getDdlClauseKeywords('CREATE TABLE i')).toEqual(['IF NOT EXISTS', 'IF']);
        expect(getDdlClauseKeywords('CREATE EXTERNAL TABLE i')).toEqual(['IF NOT EXISTS', 'IF']);
        expect(getDdlClauseKeywords('CREATE OR REPLACE VIEW i')).toEqual(['IF NOT EXISTS', 'IF']);
        expect(getDdlClauseKeywords('CREATE DATABASE i')).toEqual(['IF NOT EXISTS', 'IF']);
        expect(getDdlClauseKeywords('CREATE TABLE IF n')).toEqual(['NOT EXISTS', 'NOT']);
        expect(getDdlClauseKeywords('CREATE TABLE IF NOT e')).toEqual(['EXISTS']);
        expect(getDdlClauseKeywords('CREATE TABLE IF NOT EXISTS ')).toEqual([]);
        expect(getDdlClauseKeywords('DROP TABLE i')).toEqual(['IF EXISTS', 'IF']);
        expect(getDdlClauseKeywords('DROP DATABASE i')).toEqual(['IF EXISTS', 'IF']);
        expect(getDdlClauseKeywords('DROP TABLE IF e')).toEqual(['EXISTS']);

        expect(isDdlExistenceContinuation('CREATE TABLE IF ')).toBe(true);
        expect(isDdlExistenceContinuation('CREATE TABLE IF n')).toBe(true);
        expect(isDdlExistenceContinuation('CREATE TABLE IF NOT e')).toBe(true);
        expect(isDdlExistenceContinuation('DROP TABLE IF e')).toBe(true);
        expect(isDdlExistenceContinuation('CREATE TABLE i')).toBe(false);

        expect(isCreateRelationContext('CREATE TABLE i')).toBe(true);
        expect(isCreateRelationContext('CREATE EXTERNAL TABLE IF NOT EXISTS ')).toBe(true);
        expect(isCreateRelationContext('CREATE DATABASE i')).toBe(false);
    });
});

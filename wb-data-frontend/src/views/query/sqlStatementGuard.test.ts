import { describe, expect, it } from 'vitest';
import { detectHighRiskSql, extractStatementAtCursor, isDdlSql } from './sqlStatementGuard';

describe('sqlStatementGuard', () => {
    it('ignores semicolons inside string literals and comments when extracting statement at cursor', () => {
        const sql = "-- header; ignore\nSELECT 'a;b' FROM orders;\n/* comment; ignore */\nSELECT 2;";
        expect(extractStatementAtCursor(sql, sql.indexOf("'a;b'"))).toBe("-- header; ignore\nSELECT 'a;b' FROM orders");
        expect(extractStatementAtCursor(sql, sql.indexOf('SELECT 2'))).toBe('/* comment; ignore */\nSELECT 2');
    });

    it('falls back to the last non-empty statement instead of running the whole buffer at EOF', () => {
        const sql = 'SELECT 1;\nDROP TABLE orders;\n\n  ';
        expect(extractStatementAtCursor(sql, sql.length)).toBe('DROP TABLE orders');
        expect(extractStatementAtCursor('-- only comment\n', 5)).toBe('');
    });

    it('handles adjacent statements without off-by-one overlap', () => {
        const sql = 'SELECT 1;SELECT 2;';
        expect(extractStatementAtCursor(sql, sql.indexOf(';'))).toBe('SELECT 1');
        expect(extractStatementAtCursor(sql, sql.indexOf('SELECT 2'))).toBe('SELECT 2');
    });

    it('flags DROP, TRUNCATE, and DELETE/UPDATE without top-level WHERE as high risk', () => {
        expect(detectHighRiskSql('DROP TABLE orders')?.kind).toBe('DROP');
        expect(detectHighRiskSql('TRUNCATE TABLE orders')?.kind).toBe('TRUNCATE');
        expect(detectHighRiskSql('DELETE FROM orders')?.kind).toBe('DELETE_NO_WHERE');
        expect(detectHighRiskSql("UPDATE orders SET status = 'WHERE 1=1'")?.kind).toBe('UPDATE_NO_WHERE');
        expect(detectHighRiskSql('UPDATE orders SET x = (SELECT id FROM t WHERE id = 1)')?.kind).toBe('UPDATE_NO_WHERE');

        expect(detectHighRiskSql('DELETE FROM orders WHERE id = 1')).toBeNull();
        expect(detectHighRiskSql('UPDATE orders SET status = 1 WHERE id = 1')).toBeNull();
        expect(detectHighRiskSql('SELECT * FROM orders')).toBeNull();
        expect(detectHighRiskSql('WITH c AS (SELECT 1) INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET v = 2', 'POSTGRESQL')).toBeNull();
        expect(detectHighRiskSql('WITH c AS (SELECT 1) SELECT * FROM t FOR UPDATE', 'POSTGRESQL')).toBeNull();
        expect(detectHighRiskSql('WITH c (update) AS (SELECT 1) SELECT * FROM c', 'POSTGRESQL')).toBeNull();
        expect(detectHighRiskSql('WITH d AS (DELETE FROM orders RETURNING *) SELECT * FROM d', 'POSTGRESQL')?.kind).toBe('DELETE_NO_WHERE');
    });

    it('identifies DDL statements accurately', () => {
        expect(isDdlSql('CREATE TABLE tmp (id INT)')).toBe(true);
        expect(isDdlSql('DROP TABLE tmp')).toBe(true);
        expect(isDdlSql('ALTER TABLE tmp ADD COLUMN c INT')).toBe(true);
        expect(isDdlSql('SELECT * FROM tmp')).toBe(false);
    });
});

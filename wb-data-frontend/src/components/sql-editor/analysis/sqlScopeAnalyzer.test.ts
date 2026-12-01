import { describe, expect, it } from 'vitest';
import { analyzeSqlScopes } from './sqlScopeAnalyzer';

describe('analyzeSqlScopes', () => {
    it('extracts CTE definitions, explicit column lists, and projected columns', () => {
        const sql = [
            'WITH user_orders AS (',
            '  SELECT o.user_id, SUM(o.amount) AS total_amt, COUNT(*) cnt',
            '  FROM ods.orders o',
            '  GROUP BY o.user_id',
            '),',
            'active_users (uid, uname) AS (',
            '  SELECT id, name FROM app.users',
            ')',
            'SELECT uo. FROM user_orders uo JOIN active_users au ON uo.user_id = au.uid',
        ].join('\n');

        const cursorOffset = sql.indexOf('uo.') + 3;
        const analysis = analyzeSqlScopes(sql, cursorOffset);

        expect(analysis.ctes.map((c) => c.name)).toEqual(['user_orders', 'active_users']);
        expect(analysis.ctes[0].projectedColumns.map((c) => c.name)).toEqual(['user_id', 'total_amt', 'cnt']);
        expect(analysis.ctes[1].projectedColumns.map((c) => c.name)).toEqual(['uid', 'uname']);
        expect(analysis.activeSources.map((s) => `${s.kind}:${s.tableName}:${s.alias}`)).toEqual([
            'cte:user_orders:uo',
            'cte:active_users:au',
        ]);
    });

    it('isolates derived subquery scopes and extracts outer projected columns with wildcards', () => {
        const sql = [
            'SELECT sub. FROM (',
            '  SELECT u.id, u.email AS user_email, o.*',
            '  FROM users u',
            '  JOIN orders o ON u.id = o.user_id',
            ') sub',
        ].join('\n');

        const outerCursor = sql.indexOf('sub.') + 4;
        const outerAnalysis = analyzeSqlScopes(sql, outerCursor);
        expect(outerAnalysis.activeSources).toHaveLength(1);
        expect(outerAnalysis.activeSources[0].kind).toBe('subquery');
        expect(outerAnalysis.activeSources[0].alias).toBe('sub');
        expect(outerAnalysis.activeSources[0].projectedColumns?.map((c) => c.name)).toEqual(['id', 'user_email']);
        expect(outerAnalysis.activeSources[0].wildcardAliases).toEqual(['o']);

        const innerCursor = sql.indexOf('u.id = o.user_id') + 2;
        const innerAnalysis = analyzeSqlScopes(sql, innerCursor);
        expect(innerAnalysis.activeSources.map((s) => `${s.tableName}:${s.alias}`)).toEqual([
            'users:u',
            'orders:o',
        ]);
    });

    it('detects JOIN ... ON context when cursor is positioned right after ON', () => {
        const sql = 'SELECT * FROM users u LEFT JOIN orders o ON ';
        const analysis = analyzeSqlScopes(sql, sql.length);

        expect(analysis.activeJoinContext).toBeDefined();
        expect(analysis.activeJoinContext?.joinedSource.tableName).toBe('orders');
        expect(analysis.activeJoinContext?.joinedSource.alias).toBe('o');
        expect(analysis.activeJoinContext?.existingSources.map((s) => s.tableName)).toEqual(['users']);
    });
});

import { describe, expect, it } from 'vitest';
import { sanitizeSqlParametersForParser } from './sqlParameterSanitizer';

describe('sanitizeSqlParametersForParser', () => {
    it('replaces unquoted ^[param] tokens with equal-length identifiers while preserving newlines and positions', () => {
        const sql = 'SELECT *\nFROM orders\nWHERE limit_cnt = ^[batch_size]\n  AND id > ^[min_id]';
        const sanitized = sanitizeSqlParametersForParser(sql);

        expect(sanitized.length).toBe(sql.length);
        expect(sanitized.split('\n').length).toBe(sql.split('\n').length);
        expect(sanitized).not.toContain('^[');
        expect(sanitized.indexOf('AND id >')).toBe(sql.indexOf('AND id >'));
    });

    it('preserves ^[param] inside single-quoted string literals and comments', () => {
        const sql = [
            '-- keep ^[comment_param]',
            "SELECT * FROM orders WHERE dt = '^[bizdate]' AND tenant_id = ^[tenant_id]",
        ].join('\n');
        const sanitized = sanitizeSqlParametersForParser(sql);

        expect(sanitized).toContain('-- keep ^[comment_param]');
        expect(sanitized).toContain("'^[bizdate]'");
        expect(sanitized).not.toContain('^[tenant_id]');
        expect(sanitized.length).toBe(sql.length);
    });
});

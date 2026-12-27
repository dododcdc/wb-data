import { describe, expect, it } from 'vitest';
import {
    FLOW_NAME_HELPER_TEXT,
    FLOW_NAME_INVALID_MESSAGE,
    FLOW_NAME_MAX_LENGTH,
    FLOW_NAME_TOO_LONG_MESSAGE,
    FLOW_RENAME_NOTICE_TEXT,
    validateFlowName,
} from './flowNameValidation';

describe('validateFlowName', () => {
    it('accepts legal task names', () => {
        for (const name of ['daily_user_stats', 'a', '0start', 'a.b_c-d', 'A'.repeat(FLOW_NAME_MAX_LENGTH)]) {
            expect(validateFlowName(name)).toBeNull();
        }
    });

    it('rejects illegal task names', () => {
        for (const name of ['用户日汇总统计', 'has space', '.dotstart', '-dashstart', '_understart', '', '   ', 'a/b', 'a:b']) {
            expect(validateFlowName(name)).toBe(FLOW_NAME_INVALID_MESSAGE);
        }
    });

    it('rejects names longer than the maximum length', () => {
        expect(validateFlowName('a'.repeat(FLOW_NAME_MAX_LENGTH + 1))).toBe(FLOW_NAME_TOO_LONG_MESSAGE);
        expect(FLOW_NAME_TOO_LONG_MESSAGE).toContain('100');
    });

    it('validates the trimmed name', () => {
        expect(validateFlowName('  daily_user_stats  ')).toBeNull();
        expect(validateFlowName('  用户日汇总统计  ')).toBe(FLOW_NAME_INVALID_MESSAGE);
    });

    it('exposes stable user-facing texts', () => {
        expect(FLOW_NAME_INVALID_MESSAGE).toContain('任务名称');
        expect(FLOW_NAME_TOO_LONG_MESSAGE).toBe('任务名称长度不能超过 100 个字符');
        expect(FLOW_NAME_HELPER_TEXT).toContain('调度标识');
        expect(FLOW_RENAME_NOTICE_TEXT).toContain('重命名');
    });
});

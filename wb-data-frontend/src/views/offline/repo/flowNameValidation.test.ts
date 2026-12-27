import { describe, expect, it } from 'vitest';
import {
    FLOW_NAME_CONSECUTIVE_DOT_MESSAGE,
    FLOW_NAME_HELPER_TEXT,
    FLOW_NAME_INVALID_MESSAGE,
    FLOW_NAME_MAX_LENGTH,
    FLOW_NAME_TOO_LONG_MESSAGE,
    FLOW_RENAME_NOTICE_TEXT,
    normalizeFlowParentRelativePath,
    validateFlowName,
} from './flowNameValidation';

describe('validateFlowName', () => {
    it('接受合法任务名称并返回 null', () => {
        for (const name of ['daily_user_stats', 'a', '0start', 'a.b_c-d', 'a.b', 'a_b-c.d']) {
            expect(validateFlowName(name)).toBeNull();
        }
    });

    it('名称长度恰好等于上限时合法', () => {
        expect(validateFlowName('a'.repeat(FLOW_NAME_MAX_LENGTH))).toBeNull();
    });

    it('名称长度超过上限时返回长度超限文案', () => {
        expect(validateFlowName('a'.repeat(FLOW_NAME_MAX_LENGTH + 1))).toBe(FLOW_NAME_TOO_LONG_MESSAGE);
        expect(FLOW_NAME_TOO_LONG_MESSAGE).toBe('任务名称长度不能超过 100 个字符');
    });

    it('名称包含连续的点时返回连续点文案', () => {
        expect(validateFlowName('a..b')).toBe(FLOW_NAME_CONSECUTIVE_DOT_MESSAGE);
        expect(validateFlowName('a...b')).toBe(FLOW_NAME_CONSECUTIVE_DOT_MESSAGE);
        expect(FLOW_NAME_CONSECUTIVE_DOT_MESSAGE).toBe('任务名称不能包含连续的点（..）');
    });

    it('首尾空格不会被裁剪，直接判定为非法名称', () => {
        for (const name of [' abc ', 'abc ', ' abc', ' ']) {
            expect(validateFlowName(name)).toBe(FLOW_NAME_INVALID_MESSAGE);
        }
    });

    it('空字符串判定为非法名称', () => {
        expect(validateFlowName('')).toBe(FLOW_NAME_INVALID_MESSAGE);
    });

    it('非法字符的名称返回统一的非法名称文案', () => {
        for (const name of ['用户日汇总统计', 'has space', '.dotstart', '-dashstart', '_understart', 'a/b', 'a:b']) {
            expect(validateFlowName(name)).toBe(FLOW_NAME_INVALID_MESSAGE);
        }
    });

    it('暴露稳定的中文提示文案', () => {
        expect(FLOW_NAME_INVALID_MESSAGE).toContain('任务名称');
        expect(FLOW_NAME_CONSECUTIVE_DOT_MESSAGE).toContain('连续的点');
        expect(FLOW_NAME_HELPER_TEXT).toContain('调度标识');
        expect(FLOW_RENAME_NOTICE_TEXT).toContain('重命名');
    });
});

describe('normalizeFlowParentRelativePath', () => {
    it('只剥掉完整的根目录段，保留同名前缀的相对路径', () => {
        expect(normalizeFlowParentRelativePath('_flows_backup/T')).toBe('_flows_backup/T');
    });

    it('剥掉一次根目录段后保留后续同名目录', () => {
        expect(normalizeFlowParentRelativePath('_flows/_flows_backup/T')).toBe('_flows_backup/T');
    });

    it('剥掉根目录段后返回相对路径', () => {
        expect(normalizeFlowParentRelativePath('_flows/模拟验收')).toBe('模拟验收');
    });

    it('只有根目录段时返回空串', () => {
        expect(normalizeFlowParentRelativePath('_flows')).toBe('');
        expect(normalizeFlowParentRelativePath('_flows/')).toBe('');
    });

    it('没有根目录段时原样保留相对路径', () => {
        expect(normalizeFlowParentRelativePath('模拟验收')).toBe('模拟验收');
        expect(normalizeFlowParentRelativePath('模拟验收/子目录')).toBe('模拟验收/子目录');
    });
});

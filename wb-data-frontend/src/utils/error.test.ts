import { AxiosError, AxiosHeaders, type AxiosResponse } from 'axios';
import { describe, expect, it } from 'vitest';
import { getErrorMessage, getPushErrorMessage, getSafeDisplayText, getUserFacingErrorMessage } from './error';

describe('getErrorMessage', () => {
    it('returns timeout hint when AxiosError has ECONNABORTED code', () => {
        const error = new AxiosError('timeout of 10000ms exceeded', 'ECONNABORTED');

        expect(getErrorMessage(error, '操作失败')).toBe('请求超时，请稍后重试');
    });

    it('returns timeout hint when AxiosError has timeout message without response', () => {
        const error = new AxiosError('Timeout of 90000ms exceeded');

        expect(getErrorMessage(error, '操作失败')).toBe('请求超时，请稍后重试');
    });

    it('returns network error hint when AxiosError has no response and is not a timeout', () => {
        const error = new AxiosError('Network Error', 'ERR_NETWORK');

        expect(getErrorMessage(error, '操作失败')).toBe('网络连接失败，请检查网络');
    });

    it('prefers server message when response payload provides one', () => {
        const response = {
            data: { message: '远端分支已更新，请先拉取' },
            status: 409,
            statusText: 'Conflict',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as AxiosResponse;
        const error = new AxiosError('Conflict', 'ERR_BAD_REQUEST', undefined, undefined, response);

        expect(getErrorMessage(error, '操作失败')).toBe('远端分支已更新，请先拉取');
    });

    it('uses the written fallback for 5xx even when the server sends a message', () => {
        const response = {
            data: { code: 500, message: '服务器内部错误' },
            status: 500,
            statusText: 'Internal Server Error',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as AxiosResponse;
        const error = new AxiosError('Internal Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, response);

        expect(getErrorMessage(error, '登录失败，请稍后重试')).toBe('登录失败，请稍后重试');
    });

    it('keeps the server message for 5xx when the caller passed no fallback', () => {
        const response = {
            data: { code: 500, message: '数据源连接失败: Connection refused' },
            status: 500,
            statusText: 'Internal Server Error',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as AxiosResponse;
        const error = new AxiosError('Internal Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, response);

        expect(getErrorMessage(error, '')).toBe('数据源连接失败: Connection refused');
    });

    it('explains remote state uncertainty when a push request times out', () => {
        const timeout = new AxiosError('timeout of 90000ms exceeded', 'ECONNABORTED');

        expect(getPushErrorMessage(timeout)).toBe(
            '推送请求超时，远端可能已收到或仍在处理，请先查看分支状态或重试推送',
        );
    });

    it('scrubs balanced JSON errors before a Chinese suffix, including escaped quotes and nested braces', () => {
        expect(getSafeDisplayText('前缀：{"code":500}，请重试', '兜底')).toBe('兜底');
        expect(getPushErrorMessage('前缀：{"error":{"detail":1}}，请重试', '兜底')).toBe('兜底');
        const payload = JSON.stringify({ status: 500, context: {}, message: '名称 "}" 错误' });
        expect(getUserFacingErrorMessage(`{任务}：${payload}，请重试`)).toBe('{任务}：名称 "}" 错误，请重试');
    });

    it('preserves normal Chinese strings containing braces or quotes without loose JSON guessing', () => {
        for (const text of [
            '配置项 "branch": 不能为空',
            '字段 [{任务名}] 无效',
            '[分支拒绝]',
            '分支 {测试} at noon',
            '分支 {名称} 已存在',
        ]) {
            expect(getUserFacingErrorMessage(new Error(text), '兜底')).toBe(text);
            expect(getUserFacingErrorMessage(text, '兜底')).toBe(text);
        }
        expect(getUserFacingErrorMessage(new Error('前缀：{"code":500}'), '中文兜底')).toBe('中文兜底');
        expect(getUserFacingErrorMessage(new Error('前缀：{"message":"远端拒绝推送"}'), '中文兜底')).toBe('远端拒绝推送');
    });

    it('extracts Chinese server reason for push failures without dumping raw JSON or stacks', () => {
        const serverError = new AxiosError('Internal Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: { code: 500, message: '推送后远端分支校验未完成，请稍后重试推送' },
            status: 500,
            statusText: 'Internal Server Error',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);

        expect(getPushErrorMessage(serverError)).toBe('推送后远端分支校验未完成，请稍后重试推送');

        const rawJsonError = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: { message: '{"code":500,"error":"upstream"}' },
            status: 502,
            statusText: 'Bad Gateway',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        expect(getPushErrorMessage(rawJsonError)).toBe('推送失败，请检查网络或远端分支状态后重试推送');
        expect(getUserFacingErrorMessage(new Error('第一行原因\n    at Foo.bar (Foo.java:10)\n第二行细节'), '兜底')).toBe(
            '第一行原因\n第二行细节',
        );
    });

    it('never throws or returns non-string when error message is an object or getter throws', () => {
        const objectMessageError = new AxiosError('Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: { code: 500, message: { detail: 1 } },
            status: 500,
            statusText: 'Internal Server Error',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);

        for (const fn of [getErrorMessage, getUserFacingErrorMessage, getPushErrorMessage]) {
            expect(typeof fn(objectMessageError, '操作失败，请稍后重试')).toBe('string');
        }
        expect(getPushErrorMessage(objectMessageError)).not.toContain('object');
        expect(getUserFacingErrorMessage(objectMessageError, '操作失败，请稍后重试')).toBe('操作失败，请稍后重试');

        const nestedMessage = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: { message: { message: '上游网关明确拒绝了本次推送' } },
            status: 502,
            statusText: 'Bad Gateway',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        expect(getPushErrorMessage(nestedMessage)).toBe('上游网关明确拒绝了本次推送');

        const hostile = new Proxy({}, {
            get() { throw new Error('getter boom'); },
        });
        for (const fn of [getErrorMessage, getUserFacingErrorMessage, getPushErrorMessage]) {
            expect(fn(hostile, '安全兜底')).toBe('安全兜底');
            expect(fn(null, '安全兜底')).toBe('安全兜底');
            expect(fn(123, '安全兜底')).toBe('安全兜底');
            expect(fn(Symbol('sym'), '安全兜底')).toBe('安全兜底');
        }
    });

    it('handles string bodies, nested JSON strings, stack lines and bracketed Chinese text precisely', () => {
        const stringBodyError = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: '上游推送服务暂时不可用，请稍后重试',
            status: 502,
            statusText: 'Bad Gateway',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        expect(getPushErrorMessage(stringBodyError)).toBe('上游推送服务暂时不可用，请稍后重试');

        const jsonStringBody = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: '{"message":"远端分支受保护，禁止直接推送"}',
            status: 400,
            statusText: 'Bad Request',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        expect(getPushErrorMessage(jsonStringBody)).toBe('远端分支受保护，禁止直接推送');

        expect(getUserFacingErrorMessage(new Error('[分支拒绝]'), '兜底')).toBe('[分支拒绝]');
        expect(getUserFacingErrorMessage(new Error('请在 at noon 后再试\n    at Handler.run (Main.java:12)'), '兜底')).toBe('请在 at noon 后再试');
        expect(getUserFacingErrorMessage('{"message":"内嵌 JSON 原因"}' as never, '兜底')).toBe('内嵌 JSON 原因');
        expect(getSafeDisplayText({ message: '业务失败中文原因' }, '兜底')).toBe('业务失败中文原因');
        expect(getSafeDisplayText({ detail: 1 }, '兜底')).toBe('兜底');
        expect(getSafeDisplayText('{"code":502,"error":"bad"}', '兜底')).toBe('兜底');
    });

    it('strips no-indent Java stack frames while preserving at noon prose', () => {
        const msg = getUserFacingErrorMessage(new Error('提交失败\nat Foo.bar(File.java:1)\n   at Service.run(Service.java:2)\n请在 at noon 重试'), '兜底');
        expect(msg).toBe('提交失败\n请在 at noon 重试');
        expect(msg).toContain('at noon');
        expect(msg).not.toContain('File.java');
    });

    it('never leaks HTML error pages or mixed JSON fragments and never returns empty 5xx fallback', () => {
        const htmlErr = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: '<!DOCTYPE html><html><body><h1>502 Bad Gateway</h1></body></html>',
            status: 502,
            statusText: 'Bad Gateway',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        const pushMsg = getPushErrorMessage(htmlErr);
        expect(pushMsg).not.toMatch(/<html|<!doctype html/i);
        expect(pushMsg).not.toContain('502 Bad Gateway</');

        const mixedJson = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: '上游响应异常前缀：{"code":500}',
            status: 502,
            statusText: 'Bad Gateway',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        const mixedMsg = getPushErrorMessage(mixedJson);
        expect(mixedMsg).not.toContain('{"code"');

        const mixedWithMessage = new AxiosError('Bad Gateway', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: '前缀：{"code":502,"message":"远端仓库返回可读原因"}',
            status: 502,
            statusText: 'Bad Gateway',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        expect(getPushErrorMessage(mixedWithMessage)).toBe('远端仓库返回可读原因');

        const noBody500 = new AxiosError('Server Error', 'ERR_BAD_RESPONSE', undefined, undefined, {
            data: undefined,
            status: 500,
            statusText: 'Internal Server Error',
            headers: new AxiosHeaders(),
            config: { headers: new AxiosHeaders() },
        } as never);
        const defaultMsg = getErrorMessage(noBody500, '');
        expect(typeof defaultMsg).toBe('string');
        expect(defaultMsg.length).toBeGreaterThan(0);
    });
});

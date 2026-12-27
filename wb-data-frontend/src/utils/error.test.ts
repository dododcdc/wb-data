import { AxiosError, AxiosHeaders, type AxiosResponse } from 'axios';
import { describe, expect, it } from 'vitest';
import { getErrorMessage, getPushErrorMessage, getUserFacingErrorMessage } from './error';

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
});

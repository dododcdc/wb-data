import { AxiosError } from 'axios';

const DEFAULT_ERROR_FALLBACK = '操作失败，请稍后重试';
const SERVER_ERROR_DEFAULT = '请求失败，请稍后重试';
const STACK_FRAME_RE = /^\s*at\s+[\w$.]+\s*\(.*\)\s*$/;
const HTML_BODY_RE = /<html\b|<!doctype\s+html/i;

function isPlainRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function readPropSafely(obj: unknown, key: string): unknown {
    if (typeof obj !== 'object' || obj === null) return undefined;
    try {
        return (obj as Record<string, unknown>)[key];
    } catch {
        return undefined;
    }
}

function nonEmptyString(value: unknown): string | null {
    return typeof value === 'string' && value.trim() ? value : null;
}

/**
 * Pick explicit known string message fields from an error payload object.
 * Never coerces objects/arrays into strings.
 */
function pickKnownMessageField(obj: unknown): string | null {
    if (!isPlainRecord(obj)) return null;
    try {
        const message = readPropSafely(obj, 'message');
        const directMessage = nonEmptyString(message);
        if (directMessage) return directMessage;
        if (isPlainRecord(message)) {
            const nestedMessage = nonEmptyString(readPropSafely(message, 'message'));
            if (nestedMessage) return nestedMessage;
        }

        const errorField = readPropSafely(obj, 'error');
        const directError = nonEmptyString(errorField);
        if (directError) return directError;
        if (isPlainRecord(errorField)) {
            const nestedErrorMessage = nonEmptyString(readPropSafely(errorField, 'message'));
            if (nestedErrorMessage) return nestedErrorMessage;
        }
        return null;
    } catch {
        return null;
    }
}

function extractPayloadMessage(data: unknown): string | null {
    if (typeof data === 'string') {
        const trimmed = data.trim();
        return trimmed || null;
    }
    return pickKnownMessageField(data);
}

function stripStackLines(text: string): string {
    return text
        .split('\n')
        .filter((line) => !STACK_FRAME_RE.test(line))
        .join('\n')
        .trim();
}

function safeFallbackText(fallback: unknown, defaultFallback: string): string {
    return typeof fallback === 'string' && fallback.trim() ? fallback : defaultFallback;
}

function objectEnd(text: string, start: number) {
    let quoted = false;
    let level = 0;
    for (let i = start; i < text.length; i++) {
        const char = text[i];
        if (quoted && char === '\\') i++;
        else if (char === '"') quoted = !quoted;
        else if (!quoted && char === '{') level++;
        else if (!quoted && char === '}' && --level === 0) return i + 1;
    }
    return -1;
}

function cleanDisplayString(raw: string, fallback: string, depth = 0): string {
    if (depth > 4 || typeof raw !== 'string') return fallback;
    const cleaned = stripStackLines(raw);
    if (!cleaned || cleaned === 'Error occurred' || cleaned.startsWith('Request failed with status code')) {
        return fallback;
    }
    if (HTML_BODY_RE.test(cleaned)) {
        return fallback;
    }

    let parsed: unknown;
    let isJson = false;
    try {
        parsed = JSON.parse(cleaned);
        isJson = typeof parsed === 'object' && parsed !== null;
    } catch {
        isJson = false;
    }

    if (isJson) {
        // Only extract an explicit string `message`; never paste raw JSON payloads to users.
        const innerMessage = isPlainRecord(parsed) ? nonEmptyString(readPropSafely(parsed, 'message')) : null;
        if (innerMessage) {
            const innerCleaned = stripStackLines(innerMessage);
            return innerCleaned ? cleanDisplayString(innerCleaned, fallback, depth + 1) : fallback;
        }
        return fallback;
    }

    let start = cleaned.indexOf('{');
    for (let i = 0; i < 3 && start >= 0; i++, start = cleaned.indexOf('{', start + 1)) {
        const end = objectEnd(cleaned, start);
        if (end < 0) continue;
        let fragment: unknown;
        try {
            fragment = JSON.parse(cleaned.slice(start, end));
        } catch {
            continue;
        }
        if (!isPlainRecord(fragment)) continue;
        const message = nonEmptyString(fragment.message);
        if (end === cleaned.length) return message ? cleanDisplayString(message, fallback, depth + 1) : fallback;
        if ('code' in fragment || 'status' in fragment || 'error' in fragment) {
            if (!message) return fallback;
            return cleanDisplayString(cleaned.slice(0, start) + message + cleaned.slice(end), fallback, depth + 1);
        }
    }
    return cleaned;
}

/**
 * Extract user-friendly error message from Axios error or generic error.
 * Guaranteed to return a string and never throw.
 */
export function getErrorMessage(error: unknown, fallback: string): string {
    const safeFallback = typeof fallback === 'string' ? fallback : '';
    try {
        if (error instanceof AxiosError) {
            const data: unknown = error.response?.data;
            const status = error.response?.status;
            const payloadMessage = extractPayloadMessage(data);
            if (status && status >= 500) {
                return safeFallback || payloadMessage || SERVER_ERROR_DEFAULT;
            }
            if (payloadMessage) return payloadMessage;
            if (status === 401) return '登录已过期，请重新登录';
            if (status === 403) return '无权限执行此操作';
            if (status === 429) return '请求过于频繁，请稍后再试';
            const code = typeof error.code === 'string' ? error.code : '';
            const rawMessage = nonEmptyString(error.message) ?? '';
            if (code === 'ECONNABORTED' || rawMessage.toLowerCase().includes('timeout')) {
                return '请求超时，请稍后重试';
            }
            if (!error.response) return '网络连接失败，请检查网络';
            if (rawMessage && !rawMessage.startsWith('Request failed with status code')) return rawMessage;
        }
        const objectMessage = nonEmptyString(readPropSafely(error, 'message'));
        if (objectMessage && !objectMessage.startsWith('Request failed with status code')) return objectMessage;
        if (typeof error === 'string' && error.trim() && !error.trim().startsWith('Request failed with status code')) {
            return error.trim();
        }
        return safeFallback;
    } catch {
        return safeFallback;
    }
}

/**
 * Error message safe for persistent inline dialog blocks (never raw JSON, non-strings or stack traces).
 * Never throws under any input, including proxies with throwing getters.
 */
export function getUserFacingErrorMessage(
    error: unknown,
    fallback: string = DEFAULT_ERROR_FALLBACK,
): string {
    const safeFallback = safeFallbackText(fallback, DEFAULT_ERROR_FALLBACK);
    try {
        let raw = getErrorMessage(error, '');
        if (raw === SERVER_ERROR_DEFAULT || raw === '服务端异常，请稍后重试') {
            raw = '';
        }
        return cleanDisplayString(raw, safeFallback);
    } catch {
        return safeFallback;
    }
}

/**
 * Sanitize arbitrary backend business text fields (`message`, `warning`) safely.
 */
export function getSafeDisplayText(value: unknown, fallback = ''): string {
    const safeFallback = typeof fallback === 'string' ? fallback : '';
    try {
        if (typeof value === 'string') {
            return cleanDisplayString(value, safeFallback);
        }
        const fromRecord = pickKnownMessageField(value);
        if (fromRecord) {
            return cleanDisplayString(fromRecord, safeFallback);
        }
        return safeFallback;
    } catch {
        return safeFallback;
    }
}

/**
 * Push-specific error copy: timeouts must explain the remote branch may already be updated.
 * Never throws and never returns non-string content.
 */
export function getPushErrorMessage(
    error: unknown,
    fallback = '推送失败，请检查网络或远端分支状态后重试推送',
): string {
    const safeFallback = safeFallbackText(fallback, DEFAULT_ERROR_FALLBACK);
    try {
        const codeRaw = readPropSafely(error, 'code');
        const code = typeof codeRaw === 'string' ? codeRaw : '';
        const message = nonEmptyString(readPropSafely(error, 'message')) ?? '';
        if (code === 'ECONNABORTED' || code === 'ETIMEDOUT' || /timeout/i.test(message)) {
            return '推送请求超时，远端可能已收到或仍在处理，请先查看分支状态或重试推送';
        }
        const baseMessage = getErrorMessage(error, '');
        if (baseMessage === '请求超时，请稍后重试') {
            return '推送请求超时，远端可能已收到或仍在处理，请先查看分支状态或重试推送';
        }
    } catch {
        return safeFallback;
    }
    return getUserFacingErrorMessage(error, safeFallback);
}

import type { OfflineRepoStatus, PushResult } from '../../../api/offline';

/**
 * Prefer the frozen `pushed` field, falling back to legacy `success` when omitted.
 */
export function isPushResultSuccessful(result: Partial<PushResult> | null | undefined): boolean {
    if (!result) return false;
    if (typeof result.pushed === 'boolean') return result.pushed;
    return result.success === true;
}

function pushUnique(target: string[], seen: Set<string>, value: unknown) {
    if (typeof value !== 'string') return;
    const trimmed = value.trim();
    if (!trimmed || seen.has(trimmed)) return;
    seen.add(trimmed);
    target.push(trimmed);
}

/**
 * Extract tracked deleted file paths from whatever detail an existing repo status payload carries.
 * Current `/repo/status` only guarantees `dirty`; optional detail fields are used when present.
 */
export function extractPendingDeletionPaths(status: OfflineRepoStatus | null | undefined): string[] {
    if (!status) return [];
    const result: string[] = [];
    const seen = new Set<string>();

    if (Array.isArray(status.pendingDeletions)) {
        status.pendingDeletions.forEach((item) => pushUnique(result, seen, item));
    }
    if (Array.isArray(status.deletedFiles)) {
        status.deletedFiles.forEach((item) => pushUnique(result, seen, item));
    }
    if (Array.isArray(status.changedFlowDetails)) {
        status.changedFlowDetails.forEach((item) => {
            if (!item || typeof item.path !== 'string') return;
            const statusText = String(item.status ?? '').toUpperCase();
            if (statusText === 'DELETED' || statusText === 'D' || statusText === 'DELETE') {
                pushUnique(result, seen, item.path);
            }
        });
    }
    if (Array.isArray(status.changedFiles)) {
        status.changedFiles.forEach((raw) => {
            if (typeof raw !== 'string') return;
            // Support git porcelain entries such as " D _flows/a/flow.yaml" when present.
            if (/^(?: D|D |D\t)/.test(raw)) {
                pushUnique(result, seen, raw.slice(2).trim());
            }
        });
    }

    return result;
}

export function formatPendingDeletionsNote(count: number): string {
    return `仍有 ${count} 个已删除文件未提交`;
}

export function buildPushWarningDetail(options: {
    warning?: string | null;
    // Kept optional for call-site compatibility; warning presence follows backend `warning`.
    syncTriggered?: boolean;
    pendingDeletions?: string[];
}): string {
    const parts: string[] = [];
    const warningText = options.warning?.trim() ?? '';
    if (warningText) parts.push(warningText);

    const pendingCount = options.pendingDeletions?.length ?? 0;
    if (pendingCount > 0) {
        parts.push(`${formatPendingDeletionsNote(pendingCount)}，可在仓库提交中一并处理`);
    }

    return parts.join('；');
}

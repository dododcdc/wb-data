import { getSafeDisplayText } from '../../../utils/error';

interface PushSuccessFlagShape {
    pushed?: boolean;
    success?: boolean;
}

/**
 * Prefer the frozen `pushed` field, falling back to legacy `success` when omitted.
 */
export function isPushResultSuccessful(result: PushSuccessFlagShape | null | undefined): boolean {
    if (!result) return false;
    if (typeof result.pushed === 'boolean') return result.pushed;
    return result.success === true;
}

/**
 * Read ONLY authoritative `pendingDeletions` (normalized: strings, trimmed, non-empty, deduped).
 * Never guess deletions from bare `changedFiles` or other fields.
 */
export function extractPendingDeletionPaths(
    status: { pendingDeletions?: unknown } | null | undefined,
): string[] {
    if (!status || !Array.isArray(status.pendingDeletions)) return [];
    const result: string[] = [];
    const seen = new Set<string>();
    for (const item of status.pendingDeletions) {
        if (typeof item !== 'string') continue;
        const trimmed = item.trim();
        if (!trimmed || seen.has(trimmed)) continue;
        seen.add(trimmed);
        result.push(trimmed);
    }
    return result;
}

export function formatPendingDeletionsNote(count: number): string {
    return `仍有 ${count} 个已删除文件未提交`;
}

export function buildPushWarningDetail(options: {
    warning?: unknown;
    // Kept optional for call-site compatibility; warning presence follows backend `warning`.
    syncTriggered?: boolean;
    pendingDeletions?: string[];
}): string {
    const parts: string[] = [];
    const warningText = getSafeDisplayText(options.warning, '').trim();
    if (warningText) parts.push(warningText);

    const pendingCount = options.pendingDeletions?.length ?? 0;
    // Avoid duplicating the uncommitted-deletion note when backend warning already states it.
    if (pendingCount > 0 && !warningText.includes('删除文件')) {
        parts.push(`${formatPendingDeletionsNote(pendingCount)}，可在仓库提交中一并处理`);
    }

    return parts.join('；');
}

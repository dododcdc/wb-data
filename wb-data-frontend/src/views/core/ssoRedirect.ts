export function sanitizeSafeReturnPath(raw: string | null | undefined): string {
    if (!raw) return '/';
    const trimmed = raw.trim();
    if (!trimmed.startsWith('/') || trimmed.startsWith('//') || trimmed.startsWith('/\\') || trimmed.startsWith('/login')) {
        return '/';
    }
    return trimmed;
}

export function isSafeHttpAuthorizationUrl(raw: string | null | undefined): boolean {
    if (!raw) return false;
    try {
        const parsed = new URL(raw.trim());
        return parsed.protocol === 'https:' || parsed.protocol === 'http:';
    } catch {
        return false;
    }
}

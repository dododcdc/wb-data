export const VITE_PRELOAD_RELOAD_KEY = 'vite-preload-reloaded-at'
export const VITE_PRELOAD_COOLDOWN_MS = 30_000

export function isDynamicImportPreloadError(message: string) {
    return (
        message.includes('Failed to fetch dynamically imported module') ||
        message.includes('Importing a module script failed') ||
        message.includes('Unable to preload CSS') ||
        message.includes('Outdated Optimize Dep')
    )
}

export function recoverFromVitePreloadError(now: number = Date.now()) {
    try {
        const lastReloadRaw = sessionStorage.getItem(VITE_PRELOAD_RELOAD_KEY)
        if (lastReloadRaw) {
            const lastReloadAt = Number(lastReloadRaw)
            if (Number.isFinite(lastReloadAt) && now - lastReloadAt < VITE_PRELOAD_COOLDOWN_MS) {
                return false
            }
        }

        sessionStorage.setItem(VITE_PRELOAD_RELOAD_KEY, String(now))
    } catch {
        // sessionStorage may be unavailable in restricted browser contexts.
        return false
    }

    window.location.reload()
    return true
}

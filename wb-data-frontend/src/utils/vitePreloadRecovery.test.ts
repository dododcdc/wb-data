import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    VITE_PRELOAD_COOLDOWN_MS,
    VITE_PRELOAD_RELOAD_KEY,
    isDynamicImportPreloadError,
    recoverFromVitePreloadError,
} from './vitePreloadRecovery';

describe('vitePreloadRecovery', () => {
    const reloadMock = vi.fn();
    const originalLocation = window.location;

    beforeEach(() => {
        sessionStorage.clear();
        reloadMock.mockReset();
        Object.defineProperty(window, 'location', {
            configurable: true,
            value: { ...originalLocation, reload: reloadMock },
        });
    });

    afterEach(() => {
        Object.defineProperty(window, 'location', {
            configurable: true,
            value: originalLocation,
        });
        vi.restoreAllMocks();
    });

    it('detects dynamic import and css preload error messages across browsers', () => {
        expect(isDynamicImportPreloadError('Failed to fetch dynamically imported module: /assets/foo.js')).toBe(true);
        expect(isDynamicImportPreloadError('Importing a module script failed.')).toBe(true);
        expect(isDynamicImportPreloadError('Unable to preload CSS for /assets/foo.css')).toBe(true);
        expect(isDynamicImportPreloadError('Outdated Optimize Dep')).toBe(true);
        expect(isDynamicImportPreloadError('Network Error')).toBe(false);
    });

    it('reloads once per cooldown window and prevents alternating reload loops', () => {
        const t0 = 1_000_000;
        expect(recoverFromVitePreloadError(t0)).toBe(true);
        expect(reloadMock).toHaveBeenCalledTimes(1);
        expect(sessionStorage.getItem(VITE_PRELOAD_RELOAD_KEY)).toBe(String(t0));

        // Repeated failures within the cooldown must not reload or clear the guard.
        expect(recoverFromVitePreloadError(t0 + 1_000)).toBe(false);
        expect(recoverFromVitePreloadError(t0 + 2_000)).toBe(false);
        expect(reloadMock).toHaveBeenCalledTimes(1);

        // Once cooldown expires, a fresh deployment failure can reload once again.
        expect(recoverFromVitePreloadError(t0 + VITE_PRELOAD_COOLDOWN_MS + 1)).toBe(true);
        expect(reloadMock).toHaveBeenCalledTimes(2);
    });

    it('fails safely when sessionStorage throws', () => {
        vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
            throw new Error('storage blocked');
        });

        expect(recoverFromVitePreloadError()).toBe(false);
        expect(reloadMock).not.toHaveBeenCalled();
    });
});

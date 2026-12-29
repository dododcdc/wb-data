import type { ComponentType } from 'react';

type MonacoEditorComponent = ComponentType<Record<string, unknown>>;
type MonacoEditorReactModule = typeof import('@monaco-editor/react');

let monacoEditorPackagePromise: Promise<MonacoEditorReactModule> | null = null;
let monacoEditorModulePromise: Promise<{ default: MonacoEditorComponent }> | null = null;
let monacoEditorRuntimePromise: Promise<unknown> | null = null;

function loadMonacoEditorPackage() {
    if (!monacoEditorPackagePromise) {
        monacoEditorPackagePromise = Promise.all([
            import('@monaco-editor/react'),
            import('./monacoLocalRuntime'),
        ])
            .then(([reactMod, runtimeMod]) => {
                // Bind the locally bundled Monaco instance so @monaco-editor/loader never fetches from cdn.jsdelivr.net.
                const localMonaco = runtimeMod.getLocalMonaco();
                if (localMonaco) {
                    reactMod.loader.config({ monaco: localMonaco });
                }
                return reactMod;
            })
            .catch((error) => {
                monacoEditorPackagePromise = null;
                throw error;
            });
    }

    return monacoEditorPackagePromise;
}

/**
 * Lazy load and memoize @monaco-editor/react wired to the locally bundled Monaco runtime.
 */
export function loadSqlEditorModule() {
    if (!monacoEditorModulePromise) {
        monacoEditorModulePromise = loadMonacoEditorPackage()
            .then((mod) => ({
                default: mod.default as MonacoEditorComponent,
            }))
            .catch((error) => {
                monacoEditorModulePromise = null;
                throw error;
            });
    }

    return monacoEditorModulePromise;
}

/**
 * Preload the React wrapper and initialize the locally bundled Monaco runtime ahead of mount.
 */
export function preloadSqlEditorModule() {
    if (!monacoEditorRuntimePromise) {
        monacoEditorRuntimePromise = loadMonacoEditorPackage()
            .then((mod) => mod.loader.init())
            .catch((error) => {
                monacoEditorRuntimePromise = null;
                throw error;
            });
    }

    return Promise.all([
        loadSqlEditorModule(),
        monacoEditorRuntimePromise,
    ]).then(() => undefined);
}

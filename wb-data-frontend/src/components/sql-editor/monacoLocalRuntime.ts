import EditorWorker from 'monaco-editor/esm/vs/editor/editor.worker.js?worker';
import 'monaco-editor/esm/vs/editor/edcore.main.js';
import 'monaco-editor/esm/vs/basic-languages/sql/sql.contribution.js';
import 'monaco-editor/esm/vs/basic-languages/mysql/mysql.contribution.js';
import 'monaco-editor/esm/vs/basic-languages/pgsql/pgsql.contribution.js';
import 'monaco-editor/esm/vs/basic-languages/shell/shell.contribution.js';
import 'monaco-editor/esm/vs/basic-languages/yaml/yaml.contribution.js';
import * as monaco from 'monaco-editor/esm/vs/editor/editor.api.js';

interface MonacoEnvironmentGlobal {
    MonacoEnvironment?: {
        getWorker?: (_workerId: string, label: string) => Worker;
    };
}

let workerEnvironmentConfigured = false;

/**
 * Configure Monaco to use the locally bundled Vite worker rather than any remote CDN.
 */
export function ensureLocalMonacoEnvironment(): void {
    if (workerEnvironmentConfigured) {
        return;
    }
    const scope = globalThis as unknown as MonacoEnvironmentGlobal;
    if (!scope.MonacoEnvironment) {
        scope.MonacoEnvironment = {
            getWorker: () => new EditorWorker(),
        };
    }
    workerEnvironmentConfigured = true;
}

export function getLocalMonaco() {
    ensureLocalMonacoEnvironment();
    return monaco;
}

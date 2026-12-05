import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react';
import type * as Monaco from 'monaco-editor';
import { loadSqlEditorModule } from './sqlEditorModule';
import { defaultSqlEditorOptions } from './sqlEditorOptions';
import { setupSqlEditorCore } from './sqlEditorCore';
import type { SqlFormatOptions } from './sqlFormatting';

export interface SqlEditorProps {
    value: string;
    onChange?: (value: string) => void;
    options?: Monaco.editor.IStandaloneEditorConstructionOptions;
    formatOptions?: SqlFormatOptions;
    onMount?: (editor: Monaco.editor.IStandaloneCodeEditor, monaco: typeof Monaco) => void;
}

/**
 * Shared SQL Editor component
 * A thin wrapper around Monaco editor with SQL-specific defaults.
 * The shared core registers theme and format action.
 * Scene-specific features (completion, execution) are registered via onMount callback.
 */
const LazyMonacoEditor = lazy(() => loadSqlEditorModule());

export function SqlEditor({
    value,
    onChange,
    options,
    formatOptions,
    onMount,
}: SqlEditorProps) {
    const editorRef = useRef<Monaco.editor.IStandaloneCodeEditor | null>(null);
    const monacoRef = useRef<typeof Monaco | null>(null);
    const formatOptionsRef = useRef<SqlFormatOptions | undefined>(formatOptions);
    const onMountRef = useRef(onMount);
    const [mountedEditor, setMountedEditor] = useState<{
        editor: Monaco.editor.IStandaloneCodeEditor;
        monaco: typeof Monaco;
    } | null>(null);

    useEffect(() => {
        formatOptionsRef.current = formatOptions;
    }, [formatOptions]);

    useEffect(() => {
        onMountRef.current = onMount;
    }, [onMount]);

    useEffect(() => {
        if (!mountedEditor) return;

        // Setup shared SQL editor core (theme + format action) in a paired effect
        // so StrictMode / HMR cleanups re-register cleanly.
        const dispose = formatOptionsRef.current
            ? setupSqlEditorCore(mountedEditor.monaco, mountedEditor.editor, {
                getFormatOptions: () => formatOptionsRef.current,
            })
            : setupSqlEditorCore(mountedEditor.monaco, mountedEditor.editor);

        return () => {
            dispose();
        };
    }, [mountedEditor]);

    const handleEditorDidMount = useCallback((
        editor: Monaco.editor.IStandaloneCodeEditor,
        monaco: typeof Monaco,
    ) => {
        editorRef.current = editor;
        monacoRef.current = monaco;
        setMountedEditor({ editor, monaco });

        // Call optional onMount callback for scene-specific setup
        onMountRef.current?.(editor, monaco);
    }, []);

    return (
        <Suspense fallback={<div>Loading SQL editor…</div>}>
            <LazyMonacoEditor
                language="sql"
                value={value}
                onChange={onChange}
                options={{ ...defaultSqlEditorOptions, ...options }}
                onMount={handleEditorDidMount}
            />
        </Suspense>
    );
}

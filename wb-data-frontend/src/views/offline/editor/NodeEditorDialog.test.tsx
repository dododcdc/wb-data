import { cleanup, render, screen, fireEvent } from '@testing-library/react';
import { useEffect, useRef } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { NodeEditorDialog } from './NodeEditorDialog';
import type { OfflineFlowNode } from '../../../api/offline';
import { TooltipProvider } from '../../../components/ui/tooltip';
import type { DataSourceOption } from '../../../components/DataSourceSelect';

const dataSourceSelectPropsSpy = vi.fn();
const sqlEditorPropsSpy = vi.fn();
const transferNodeDialogPropsSpy = vi.fn();
const sqlCompletionDisposeSpy = vi.fn();
const registerSqlCompletionProviderSpy = vi.fn(() => ({ dispose: sqlCompletionDisposeSpy }));
const useNodeEditorSqlCompletionSpy = vi.fn((params?: unknown) => {
    void params;
    return {
        registerCompletionProvider: registerSqlCompletionProviderSpy,
    };
});

// Mock the shared SqlEditor to verify SQL nodes use it
vi.mock('../../../components/sql-editor/SqlEditor', () => ({
    SqlEditor: (props: {
        value: string;
        options?: unknown;
        onChange?: (value: string) => void;
        onMount?: (editor: {
            focus: () => void;
            getModel: () => null;
            getValue: () => string;
            setValue: (next: string) => void;
        }, monaco: Record<string, unknown>) => void;
    }) => {
        sqlEditorPropsSpy(props);
        const valueRef = useRef(props.value);
        const onChangeRef = useRef(props.onChange);
        const onMountRef = useRef(props.onMount);
        valueRef.current = props.value;
        onChangeRef.current = props.onChange;
        onMountRef.current = props.onMount;

        useEffect(() => {
            onMountRef.current?.({
                focus: vi.fn(),
                getModel: () => null,
                getValue: () => valueRef.current,
                setValue: (next: string) => onChangeRef.current?.(next),
            }, {});
        }, []);

        return <div data-testid="shared-sql-editor">{props.value}</div>;
    },
}));

vi.mock('./useNodeEditorSqlCompletion', () => ({
    useNodeEditorSqlCompletion: (params: unknown) => useNodeEditorSqlCompletionSpy(params),
}));

// Mock the sql editor module for Shell nodes
vi.mock('../../../components/sql-editor/sqlEditorModule', () => ({
    loadSqlEditorModule: () => Promise.resolve({
        default: ({ value }: { value: string }) => <div data-testid="raw-monaco-editor">{value}</div>,
    }),
}));

// Mock the sql editor theme
vi.mock('../../../components/sql-editor/sqlEditorTheme', () => ({
    registerSqlEditorTheme: vi.fn(),
}));

vi.mock('../../../components/DataSourceSelect', () => ({
    DataSourceSelect: (props: {
        value?: string;
        selectedOption?: DataSourceOption | null;
        options: DataSourceOption[];
    }) => {
        dataSourceSelectPropsSpy(props);
        return <div data-testid="data-source-select">{props.value ?? props.selectedOption?.value ?? ''}</div>;
    },
}));

// Mock data source hook
vi.mock('./useNodeEditorDataSources', () => ({
    prefetchNodeEditorDataSources: vi.fn(() => Promise.resolve()),
    useNodeEditorDataSources: ({ initialDataSourceId }: { initialDataSourceId?: number }) => ({
        currentDataSourceId: initialDataSourceId,
        selectedDataSource: null,
        options: [],
        loading: false,
        loadingMore: false,
        hasMore: false,
        handleSearchKeywordChange: vi.fn(),
        loadMore: vi.fn(),
        setCurrentDataSourceId: vi.fn(),
    }),
}));

// Mock data source rules
vi.mock('./nodeEditorDataSourceRules', () => ({
    buildNodeEditorDataSourceOptions: () => [],
}));

vi.mock('../transfer/TransferNodeDialog', () => ({
    TransferNodeDialog: (props: unknown) => {
        transferNodeDialogPropsSpy(props);
        return <div data-testid="transfer-node-dialog" />;
    },
}));

afterEach(() => {
    cleanup();
    dataSourceSelectPropsSpy.mockClear();
    sqlEditorPropsSpy.mockClear();
    transferNodeDialogPropsSpy.mockClear();
    sqlCompletionDisposeSpy.mockClear();
    registerSqlCompletionProviderSpy.mockClear();
    useNodeEditorSqlCompletionSpy.mockClear();
});

const makeSqlNode = (overrides?: Partial<OfflineFlowNode>): OfflineFlowNode => ({
    taskId: 'sql_1',
    kind: 'MYSQL',
    scriptContent: 'select 1',
    dataSourceId: 7,
    ...overrides,
} as OfflineFlowNode);

const makeShellNode = (overrides?: Partial<OfflineFlowNode>): OfflineFlowNode => ({
    taskId: 'shell_1',
    kind: 'SHELL',
    scriptContent: 'echo hello',
    ...overrides,
} as OfflineFlowNode);

const makeTransferNode = (overrides?: Partial<OfflineFlowNode>): OfflineFlowNode => ({
    taskId: 'transfer_1',
    kind: 'TRANSFER',
    ...overrides,
} as OfflineFlowNode);

describe('NodeEditorDialog', () => {
    it('uses the shared SqlEditor for SQL nodes and shows the data source picker', () => {
        render(
            <TooltipProvider>
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={makeSqlNode()}
                content="select 1"
                onOpenChange={() => {}}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />
            </TooltipProvider>,
        );

        const editor = screen.getByTestId('shared-sql-editor');
        expect(editor.textContent).toBe('select 1');
        expect(screen.getByText('数据源')).toBeTruthy();

        const toolbar = document.querySelector('.dialog-toolbar');
        expect(toolbar?.className).toContain('offline-node-editor-toolbar');
        expect(dataSourceSelectPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            size: 'compact',
        }));
        expect(sqlEditorPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            options: expect.objectContaining({
                padding: { top: 8, bottom: 8 },
            }),
        }));
    });

    it('keeps the selected data source value visible while the selected option is resolving', () => {
        vi.mocked(dataSourceSelectPropsSpy).mockClear();

        render(
            <TooltipProvider>
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={makeSqlNode()}
                content="select 1"
                onOpenChange={() => {}}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />
            </TooltipProvider>,
        );

        expect(dataSourceSelectPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            value: '7',
        }));
        expect(screen.getByTestId('data-source-select').textContent).toBe('7');
    });

    it('uses the shared SqlEditor for HIVE_SQL nodes', () => {
        render(
            <TooltipProvider>
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={makeSqlNode({ kind: 'HIVE_SQL', taskId: 'hive_1' })}
                content="select * from t"
                onOpenChange={() => {}}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />
            </TooltipProvider>,
        );

        const editor = screen.getByTestId('shared-sql-editor');
        expect(editor.textContent).toBe('select * from t');
    });

    it('does not render the data source picker for Shell nodes', () => {
        render(
            <TooltipProvider>
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={makeShellNode()}
                content="echo hello"
                onOpenChange={() => {}}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />
            </TooltipProvider>,
        );

        // Shell nodes should NOT have the data source label
        expect(screen.queryByText('数据源')).toBeNull();
    });

    it('routes transfer nodes to the transfer configuration dialog', () => {
        render(
            <TooltipProvider>
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={makeTransferNode()}
                content=""
                onOpenChange={() => {}}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />
            </TooltipProvider>,
        );

        expect(screen.getByTestId('transfer-node-dialog')).toBeTruthy();
        expect(screen.queryByTestId('raw-monaco-editor')).toBeNull();
    });

    it('reopens transfer nodes with a local transfer draft before the last saveable transfer', () => {
        const saveableTransfer = {
            source: { dataSourceId: 1, dataSourceType: 'MYSQL' as const, table: 'orders' },
            target: { dataSourceId: 2, dataSourceType: 'HIVE' as const, table: 'dwd_orders', writeMode: 'append' as const },
            fieldMappings: [{ target: 'id', kind: 'source_field' as const, source: 'id' }],
            partitions: [],
        };
        const localDraft = {
            ...saveableTransfer,
            target: { ...saveableTransfer.target, table: 'dwd_payments' },
            fieldMappings: [],
        };

        render(
            <TooltipProvider>
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={makeTransferNode({
                    transfer: saveableTransfer,
                    transferDraft: localDraft,
                    transferDraftValid: false,
                })}
                content=""
                onOpenChange={() => {}}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />
            </TooltipProvider>,
        );

        expect(transferNodeDialogPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            value: localDraft,
        }));
    });

    it('returns null when activeNode is null', () => {
        const { container } = render(
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={null}
                content=""
                onOpenChange={() => {}}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />,
        );

        expect(container.innerHTML).toBe('');
    });

    it('uses the shared close affordance contract for the top-bar close action', () => {
        const onOpenChange = vi.fn();

        render(
            <TooltipProvider>
            <NodeEditorDialog
                open
                groupId={1}
                activeNode={makeShellNode()}
                content="echo hello"
                onOpenChange={onOpenChange}
                onTempSave={() => {}}
                onContentChange={() => {}}
            />
            </TooltipProvider>,
        );

        const closeButton = screen.getByRole('button', { name: '关闭' });
        expect(closeButton.getAttribute('data-slot')).toBe('dialog-close');
        expect(closeButton.className).toContain('dialog-close-button');
        expect(closeButton.className).toContain('offline-node-editor-close');

        fireEvent.click(closeButton);
        expect(onOpenChange).toHaveBeenCalledWith(false);
    });

    it('shows collapsible Hive parameter drawer only on HIVE_SQL nodes and emits hiveConf updates', () => {
        const onDraftChange = vi.fn();
        const hiveNode: OfflineFlowNode = {
            taskId: 'hive_1',
            kind: 'HIVE_SQL',
            scriptPath: 'scripts/demo/hive_1.sql',
            scriptContent: 'SELECT 1;',
            dataSourceId: 2,
            dataSourceType: 'HIVE',
            hiveConf: {
                'hive.exec.dynamic.partition': 'true',
            },
        };

        const { rerender } = render(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    groupId={1}
                    activeNode={makeSqlNode()}
                    content="select 1"
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={() => {}}
                    onDraftChange={onDraftChange}
                />
            </TooltipProvider>,
        );

        expect(screen.queryByTestId('hive-conf-drawer-toggle')).toBeNull();
        expect(screen.queryByTestId('hive-conf-drawer')).toBeNull();

        rerender(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    groupId={1}
                    activeNode={hiveNode}
                    content="SELECT 1;"
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={() => {}}
                    onDraftChange={onDraftChange}
                />
            </TooltipProvider>,
        );

        const toggle = screen.getByTestId('hive-conf-drawer-toggle');
        expect(toggle.getAttribute('aria-expanded')).toBe('false');
        expect(toggle.textContent).toContain('1');
        expect(screen.queryByTestId('hive-conf-drawer')).toBeNull();

        fireEvent.click(toggle);
        expect(toggle.getAttribute('aria-expanded')).toBe('true');
        expect(screen.getByTestId('hive-conf-drawer')).toBeTruthy();

        const presetsToggle = screen.getByTestId('hive-conf-presets-toggle');
        expect(presetsToggle.getAttribute('aria-expanded')).toBe('false');
        fireEvent.click(presetsToggle);

        fireEvent.click(screen.getByRole('button', { name: /非严格分区模式/i }));
        expect(onDraftChange).toHaveBeenLastCalledWith(
            'SELECT 1;',
            2,
            'HIVE',
            {
                'hive.exec.dynamic.partition': 'true',
                'hive.exec.dynamic.partition.mode': 'nonstrict',
            },
        );
    });

    it('renders the SQL format button for SQL nodes and formats HiveSQL with leading commas', () => {
        const onContentChange = vi.fn();
        render(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    groupId={1}
                    activeNode={makeSqlNode({ kind: 'HIVE_SQL', taskId: 'hive_fmt' })}
                    content="select a, b, c from ods.orders where dt = '^[bizdate]'"
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={onContentChange}
                />
            </TooltipProvider>,
        );

        expect(sqlEditorPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            formatOptions: { language: 'hive', commaPosition: 'before' },
        }));

        const formatBtn = screen.getByTestId('sql-format-button');
        expect((formatBtn as HTMLButtonElement).disabled).toBe(false);
        expect(formatBtn.textContent).toBe('');
        expect(formatBtn.getAttribute('aria-label')).toBe('格式化 SQL');
        fireEvent.click(formatBtn);

        expect(onContentChange).toHaveBeenCalledWith([
            'SELECT',
            '  a',
            '  , b',
            '  , c',
            'FROM',
            '  ods.orders',
            'WHERE',
            "  dt = '^[bizdate]'",
        ].join('\n'));
    });

    it('hides the SQL format button for Shell and Transfer nodes and disables it on empty SQL', () => {
        const { rerender } = render(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    groupId={1}
                    activeNode={makeSqlNode({ kind: 'HIVE_SQL', taskId: 'hive_empty' })}
                    content="   "
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={() => {}}
                />
            </TooltipProvider>,
        );

        expect((screen.getByTestId('sql-format-button') as HTMLButtonElement).disabled).toBe(true);

        rerender(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    groupId={1}
                    activeNode={makeShellNode()}
                    content="echo hello"
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={() => {}}
                />
            </TooltipProvider>,
        );
        expect(screen.queryByTestId('sql-format-button')).toBeNull();

        rerender(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    groupId={1}
                    activeNode={makeTransferNode()}
                    content=""
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={() => {}}
                />
            </TooltipProvider>,
        );
        expect(screen.queryByTestId('sql-format-button')).toBeNull();
    });

    it('renders read-only mode across SQL, Hive config, and Transfer nodes without mutating drafts', () => {
        const onTempSave = vi.fn();
        const onContentChange = vi.fn();
        const onDraftChange = vi.fn();
        const onTransferChange = vi.fn();
        const { rerender } = render(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    readOnly
                    groupId={1}
                    activeNode={makeSqlNode({
                        kind: 'HIVE_SQL',
                        taskId: 'hive_online',
                        hiveConf: { 'hive.exec.dynamic.partition': 'true' },
                    })}
                    content="SELECT 1"
                    parameterDefinitions={[
                        {
                            key: 'biz_date',
                            valueSource: 'CONSTANT',
                            constantValue: '2026-11-14',
                            offsetDays: 0,
                            sortOrder: 1,
                        },
                    ]}
                    onOpenChange={vi.fn()}
                    onTempSave={onTempSave}
                    onContentChange={onContentChange}
                    onDraftChange={onDraftChange}
                    onTransferChange={onTransferChange}
                />
            </TooltipProvider>,
        );

        expect(screen.getByText('线上只读')).toBeTruthy();
        expect(screen.queryByTestId('sql-format-button')).toBeNull();
        expect(screen.queryByRole('button', { name: '插入参数' })).toBeNull();
        expect(dataSourceSelectPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            disabled: true,
        }));
        expect(sqlEditorPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            options: expect.objectContaining({ readOnly: true }),
        }));

        // Hive config drawer stays accessible in read-only mode
        fireEvent.click(screen.getByTestId('hive-conf-drawer-toggle'));
        expect((screen.getByLabelText('参数名 1') as HTMLInputElement).readOnly).toBe(true);
        expect(screen.queryByTestId('hive-conf-presets-toggle')).toBeNull();
        expect(onDraftChange).not.toHaveBeenCalled();

        rerender(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    readOnly
                    groupId={1}
                    activeNode={makeTransferNode()}
                    content=""
                    onOpenChange={vi.fn()}
                    onTempSave={onTempSave}
                    onContentChange={onContentChange}
                    onDraftChange={onDraftChange}
                    onTransferChange={onTransferChange}
                />
            </TooltipProvider>,
        );

        expect(transferNodeDialogPropsSpy).toHaveBeenCalledWith(expect.objectContaining({
            readOnly: true,
        }));
        expect(onTempSave).not.toHaveBeenCalled();
        expect(onDraftChange).not.toHaveBeenCalled();
        expect(onTransferChange).not.toHaveBeenCalled();
    });

    it('registers SQL completion for editable SQL nodes and skips registration in read-only mode', () => {
        const params = [
            {
                key: 'biz_date',
                valueSource: 'CONSTANT' as const,
                constantValue: '2026-11-14',
                offsetDays: 0,
                sortOrder: 1,
            },
        ];

        const { rerender, unmount } = render(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    groupId={1}
                    activeNode={makeSqlNode({ kind: 'MYSQL', dataSourceId: 7 })}
                    content="SELECT 1"
                    parameterDefinitions={params}
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={() => {}}
                />
            </TooltipProvider>,
        );

        expect(useNodeEditorSqlCompletionSpy).toHaveBeenCalledWith(expect.objectContaining({
            open: true,
            readOnly: false,
            groupId: 1,
            nodeKind: 'MYSQL',
            dataSourceId: 7,
            parameterDefinitions: params,
        }));
        expect(registerSqlCompletionProviderSpy).toHaveBeenCalledTimes(1);

        registerSqlCompletionProviderSpy.mockClear();

        rerender(
            <TooltipProvider>
                <NodeEditorDialog
                    open
                    readOnly
                    groupId={1}
                    activeNode={makeSqlNode({ kind: 'MYSQL', dataSourceId: 7 })}
                    content="SELECT 1"
                    parameterDefinitions={params}
                    onOpenChange={() => {}}
                    onTempSave={() => {}}
                    onContentChange={() => {}}
                />
            </TooltipProvider>,
        );

        expect(sqlCompletionDisposeSpy).toHaveBeenCalled();
        expect(registerSqlCompletionProviderSpy).not.toHaveBeenCalled();

        unmount();
    });
});

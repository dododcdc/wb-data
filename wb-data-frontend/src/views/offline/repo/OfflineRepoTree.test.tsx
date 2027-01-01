import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { createRef, type ComponentProps } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { FileTree, FileTreeDirectoryHandle, FileTreeDragAndDropConfig, FileTreeDropResult, FileTreeOptions } from '@pierre/trees';
import type { FileTree as FileTreeRenderer } from '@pierre/trees/react';

import type { OfflineRepoTreeNode } from '../../../api/offline';
import { OfflineRepoTree, type OfflineRepoTreeHandle } from './OfflineRepoTree';

let model: FileTree;
let options: FileTreeOptions;
let rendererProps: ComponentProps<typeof FileTreeRenderer>;
vi.mock('@pierre/trees/react', async (importOriginal) => {
    const actual = await importOriginal<typeof import('@pierre/trees/react')>();
    return {
        ...actual,
        useFileTree: (input: FileTreeOptions) => {
            const result = actual.useFileTree(input);
            if (model !== result.model) options = input;
            model = result.model;
            return result;
        },
        // Keep the real model, selection notifications, search and mutations; omit only the visual renderer.
        FileTree: (input: ComponentProps<typeof FileTreeRenderer>) => {
            rendererProps = input;
            return <div data-testid="file-tree" />;
        },
    };
});

afterEach(cleanup);

function node(kind: OfflineRepoTreeNode['kind'], path: string, children: OfflineRepoTreeNode[] = []): OfflineRepoTreeNode {
    return {
        id: path, kind, name: path.split('/').pop() ?? 'root',
        path: kind === 'FLOW' ? `_flows/${path}/flow.yaml` : `_flows/${path}`,
        children, scheduleState: 'NONE', schedulePeriod: null, dependencyCount: 0,
    };
}

const root = node('ROOT', '', [
    node('DIRECTORY', 'x', [
        node('FLOW', 'x/task'),
        node('DIRECTORY', 'x/sub', [node('FLOW', 'x/sub/leaf')]),
        node('DIRECTORY', 'x/closed'),
    ]),
    node('DIRECTORY', 'y', [node('FLOW', 'y/task'), node('FLOW', 'y/sub')]),
    node('DIRECTORY', 'z', [node('DIRECTORY', 'z/task'), node('DIRECTORY', 'z/sub')]),
]);

function mount(overrides: Partial<ComponentProps<typeof OfflineRepoTree>> = {}) {
    const props = { root, dataKey: '4:main', selectedTreePath: null, canWrite: true, onOpenFlow: vi.fn(), ...overrides };
    const ref = createRef<OfflineRepoTreeHandle>();
    return { ...render(<OfflineRepoTree {...props} ref={ref} />), props, ref };
}

function directory(path: string) {
    return model.getItem(path) as FileTreeDirectoryHandle;
}

function drop(draggedPaths: string[], directoryPath: string | null): FileTreeDropResult {
    return {
        draggedPaths, operation: 'move',
        target: { directoryPath, flattenedSegmentPath: null, hoveredPath: directoryPath, kind: directoryPath ? 'directory' : 'root' },
    };
}

function dragOptions() {
    return options.dragAndDrop as FileTreeDragAndDropConfig;
}

describe('OfflineRepoTree with the real Trees model', () => {
    it('uses the page font at 14px without changing virtual row height', () => {
        mount();
        expect(rendererProps.style).toMatchObject({
            '--trees-font-family-override': 'var(--font-sans)',
            '--trees-font-size-override': '0.875rem',
        });
        expect(options.itemHeight).toBe(30);
    });

    it('exposes full names across the shadow boundary and updates recycled labels without replacing badge titles', () => {
        const view = mount();
        const shadow = screen.getByTestId('file-tree').attachShadow({ mode: 'open' });
        const row = document.createElement('button');
        row.dataset.type = 'item';
        const label = document.createElement('div');
        label.dataset.itemSection = 'content';
        const text = document.createElement('span');
        text.textContent = 'crm…';
        label.append(text);
        const badge = document.createElement('span');
        badge.title = '天调度 · 已启用';
        row.append(label, badge);
        shadow.append(row);
        for (const name of ['crm_sales_daily_analysis', '每日销售分析_含中文及"引号"']) {
            row.setAttribute('aria-label', name);
            fireEvent.mouseMove(text, { composed: true });
            expect(label.title).toBe(name);
        }
        fireEvent.mouseMove(badge, { composed: true });
        expect(badge.title).toBe('天调度 · 已启用');
        expect(row.hasAttribute('title')).toBe(false);
        expect(view.props.onOpenFlow).not.toHaveBeenCalled();
    });

    it('renders schedule badges from the initial tree without selecting or opening a flow', async () => {
        const { renderScheduleBadge } = await import('./offlineTreeBadges');
        const view = mount({
            root: node('ROOT', '', [
                { ...node('FLOW', 'daily'), scheduleState: 'ENABLED', schedulePeriod: 'DAILY' },
                { ...node('FLOW', 'weekly'), scheduleState: 'DISABLED', schedulePeriod: 'WEEKLY' },
                node('FLOW', 'plain'),
            ]),
            recentFlowNodes: [
                { ...node('FLOW', 'weekly'), scheduleState: 'DISABLED', schedulePeriod: 'WEEKLY' },
                { ...node('FLOW', 'daily'), scheduleState: 'ENABLED', schedulePeriod: 'DAILY' },
            ],
            renderBadge: renderScheduleBadge,
        });
        const visibleRows = model.getVisibleRows(0, model.getVisibleCount() - 1);
        expect(visibleRows.map((row) => row.path)).toEqual([
            '最近操作/',
            '最近操作/weekly',
            '最近操作/daily',
            'daily',
            'plain',
            'weekly',
        ]);
        const decorations = Object.fromEntries(visibleRows
            .map((row) => [row.path, options.renderRowDecoration?.({ item: row, row })?.title ?? null]));
        expect(decorations).toEqual({
            '最近操作/': null,
            '最近操作/weekly': '周调度 · 已停用',
            '最近操作/daily': '天调度 · 已启用',
            daily: '天调度 · 已启用',
            weekly: '周调度 · 已停用',
            plain: null,
        });
        expect(model.getSelectedPaths()).toEqual([]);
        expect(view.props.onOpenFlow).not.toHaveBeenCalled();
    });

    it('synchronizes programmatic selection, refreshes and clearing without opening a flow', () => {
        const view = mount({ selectedTreePath: 'x/task' });
        expect(model.getSelectedPaths()).toEqual(['x/task']);
        view.rerender(<OfflineRepoTree {...view.props} selectedTreePath="y/task" />);
        expect(model.getSelectedPaths()).toEqual(['y/task']);
        view.rerender(<OfflineRepoTree {...view.props} root={{ ...root }} selectedTreePath="y/task" />);
        expect(model.getSelectedPaths()).toEqual(['y/task']);
        // Clearing a multi-selection emits an intermediate selection containing the other flow.
        act(() => model.getItem('x/task')!.select());
        expect(model.getSelectedPaths()).toEqual(['y/task', 'x/task']);
        view.rerender(<OfflineRepoTree {...view.props} selectedTreePath={null} />);
        expect(model.getSelectedPaths()).toEqual([]);
        expect(view.props.onOpenFlow).not.toHaveBeenCalled();
    });

    it('only selects on single click and opens a flow on double click across both recent and business nodes', () => {
        const view = mount({ recentFlowNodes: [node('FLOW', 'x/sub/leaf')] });
        act(() => model.getItem('x/task')!.select());
        expect(view.props.onOpenFlow).not.toHaveBeenCalled();

        fireEvent.doubleClick(screen.getByTestId('file-tree'));
        expect(view.props.onOpenFlow).toHaveBeenCalledTimes(1);
        expect(view.props.onOpenFlow).toHaveBeenCalledWith('_flows/x/task/flow.yaml');

        const shadow = screen.getByTestId('file-tree').attachShadow({ mode: 'open' });
        const recentRow = document.createElement('button');
        recentRow.dataset.type = 'item';
        recentRow.dataset.itemPath = '最近操作/leaf';
        shadow.append(recentRow);

        fireEvent.doubleClick(recentRow, { composed: true });
        expect(view.props.onOpenFlow).toHaveBeenCalledTimes(2);
        expect(view.props.onOpenFlow).toHaveBeenLastCalledWith('_flows/x/sub/leaf/flow.yaml');
        view.rerender(<OfflineRepoTree {...view.props} recentFlowNodes={[node('FLOW', 'x/sub/leaf')]} selectedTreePath="x/sub/leaf" />);
        expect(model.getSelectedPaths()).toEqual(['最近操作/leaf']);
        expect(directory('x/').isExpanded()).toBe(false);
    });

    it('keeps a recent item selected when its business directory is not lazy-loaded yet', () => {
        const collapsedRoot = node('ROOT', '', [node('DIRECTORY', 'x', [])]);
        const view = mount({
            root: collapsedRoot,
            recentFlowNodes: [node('FLOW', 'x/unloaded')],
        });
        expect(model.getItem('x/unloaded')).toBeNull();
        expect(model.getItem('最近操作/unloaded')).not.toBeNull();

        const shadow = screen.getByTestId('file-tree').attachShadow({ mode: 'open' });
        const recentRow = document.createElement('button');
        recentRow.dataset.type = 'item';
        recentRow.dataset.itemPath = '最近操作/unloaded';
        shadow.append(recentRow);

        act(() => model.getItem('最近操作/unloaded')!.select());
        fireEvent.doubleClick(recentRow, { composed: true });
        expect(view.props.onOpenFlow).toHaveBeenCalledWith('_flows/x/unloaded/flow.yaml');

        view.rerender(<OfflineRepoTree {...view.props} selectedTreePath="x/unloaded" />);
        expect(model.getSelectedPaths()).toEqual(['最近操作/unloaded']);
    });

    it('reveals a nested flow by expanding ancestor business folders and selecting its canonical path', () => {
        const view = mount({
            recentFlowNodes: [node('FLOW', 'x/sub/leaf')],
            selectedTreePath: 'x/sub/leaf',
        });
        expect(directory('最近操作/').isExpanded()).toBe(true);
        expect(directory('x/').isExpanded()).toBe(false);
        expect(directory('x/sub/').isExpanded()).toBe(false);

        act(() => view.ref.current!.revealFlow('_flows/x/sub/leaf/flow.yaml'));
        expect(directory('x/').isExpanded()).toBe(true);
        expect(directory('x/sub/').isExpanded()).toBe(true);
        expect(model.getSelectedPaths()).toEqual(['x/sub/leaf']);
        expect(model.getVisibleRows(0, model.getVisibleCount()).map((row) => row.path)).toContain('x/sub/leaf');
    });

    it('preserves expanded descendants hidden under a collapsed parent on root updates', () => {
        const view = mount();
        act(() => {
            directory('x/').expand();
            directory('x/sub/').expand();
            directory('x/closed/').collapse();
            directory('x/').collapse();
        });
        expect(directory('x/sub/').isExpanded()).toBe(true);
        expect(model.getVisibleRows(0, model.getVisibleCount()).map((row) => row.path)).not.toContain('x/sub/');

        view.rerender(<OfflineRepoTree {...view.props} root={{ ...root, children: [...root.children, node('FLOW', 'new')] }} />);
        expect.soft(directory('x/').isExpanded()).toBe(false);
        expect(directory('x/sub/').isExpanded()).toBe(true);
        expect(directory('x/closed/').isExpanded()).toBe(false);
        act(() => directory('x/').expand());
        expect(model.getVisibleRows(0, model.getVisibleCount()).map((row) => row.path)).toContain('x/sub/leaf');
    });

    it('expands only 最近操作/ by default and resets business directories to collapsed when scope changes', () => {
        const view = mount({ recentFlowNodes: [node('FLOW', 'x/task')] });
        expect(directory('最近操作/').isExpanded()).toBe(true);
        expect(directory('x/').isExpanded()).toBe(false);
        expect(directory('y/').isExpanded()).toBe(false);

        act(() => {
            directory('最近操作/').collapse();
            directory('x/').expand();
        });
        view.rerender(<OfflineRepoTree {...view.props} recentFlowNodes={[node('FLOW', 'x/task')]} dataKey="4:feature" />);
        expect(directory('最近操作/').isExpanded()).toBe(true);
        expect(directory('x/').isExpanded()).toBe(false);
    });

    it.each([null, ''])('shows no-match feedback and restores the tree when search is cleared with %s', (clearValue) => {
        const view = mount();
        act(() => view.ref.current!.setSearch('missing-directory'));
        expect(model.getSearchMatchingPaths()).toEqual([]);
        expect(screen.getByRole('status').textContent).toBe('没有匹配的目录');
        expect(screen.getByTestId('file-tree').parentElement!.hidden).toBe(true);
        act(() => view.ref.current!.setSearch(clearValue));
        expect(model.getSearchValue()).toBe('');
        expect(screen.queryByRole('status')).toBeNull();
        expect(screen.getByTestId('file-tree').parentElement!.hidden).toBe(false);
        expect(view.props.onOpenFlow).not.toHaveBeenCalled();
    });

    it('recomputes no-match feedback when refreshed directories match the active search', () => {
        const view = mount({ directoriesOnly: true, readonly: true });
        act(() => view.ref.current!.setSearch('new-directory'));
        expect(screen.getByRole('status')).toBeTruthy();
        view.rerender(<OfflineRepoTree {...view.props} root={{ ...root, children: [...root.children, node('DIRECTORY', 'new-directory')] }} />);
        expect(screen.queryByRole('status')).toBeNull();
        expect(model.getSearchMatchingPaths()).toContain('new-directory/');
        view.rerender(<OfflineRepoTree {...view.props} />);
        expect(screen.getByRole('status')).toBeTruthy();
    });

    it('searches directories without selecting them and omits context menus and dragging in readonly pickers', () => {
        const onSelectDirectory = vi.fn();
        const view = mount({ directoriesOnly: true, readonly: true, canWrite: false, onSelectDirectory });
        expect(model.getItem('x/task')).toBeNull();
        expect(model.getComposition()?.contextMenu).toBeUndefined();
        expect(rendererProps.renderContextMenu).toBeUndefined();
        expect(options.dragAndDrop).toBe(false);
        act(() => view.ref.current!.setSearch('missing-directory'));
        act(() => view.ref.current!.setSearch('sub'));
        expect(model.getSearchMatchingPaths()).toContain('x/sub/');
        expect(screen.queryByRole('status')).toBeNull();
        expect(screen.getByTestId('file-tree').parentElement!.hidden).toBe(false);
        expect(onSelectDirectory).not.toHaveBeenCalled();
        act(() => model.getItem('x/sub/')!.select());
        expect(onSelectDirectory).toHaveBeenCalledTimes(1);
        expect(onSelectDirectory).toHaveBeenCalledWith('x/sub/');
        expect(view.props.onOpenFlow).not.toHaveBeenCalled();
    });

    it('checks current write permission, blocks dragging recent items, and only accepts single-node drags', () => {
        const view = mount({ recentFlowNodes: [node('FLOW', 'x/task')] });
        const drag = dragOptions();
        expect(drag.canDrag!(['x/task'])).toBe(true);
        expect(drag.canDrag!(['最近操作/'])).toBe(false);
        expect(drag.canDrag!(['最近操作/task'])).toBe(false);
        expect(drag.canDrag!([])).toBe(false);
        expect(drag.canDrag!(['x/task', 'y/task'])).toBe(false);
        expect(drag.canDrop!(drop([], null))).toBe(false);
        expect(drag.canDrop!(drop(['x/task', 'y/task'], null))).toBe(false);
        expect(drag.canDrop!(drop(['x/task'], '最近操作/'))).toBe(false);
        expect(drag.canDrop!(drop(['最近操作/task'], 'y/'))).toBe(false);
        view.rerender(<OfflineRepoTree {...view.props} canWrite={false} />);
        expect(drag.canDrag!(['x/task'])).toBe(false);
        expect(drag.canDrop!(drop(['x/task'], null))).toBe(false);
        view.rerender(<OfflineRepoTree {...view.props} />);
        expect(drag.canDrag!(['x/task'])).toBe(true);
        expect(drag.canDrop!(drop(['x/task'], null))).toBe(true);
    });

    it.each([
        ['x/task', 'x/'], // unchanged parent
        ['x/', null],
        ['x/', 'x/'], // self
        ['x/', 'x/sub/'], // descendant
        ['x/task', 'y/'], // flow collides with flow
        ['x/task', 'z/'], // flow collides with directory
        ['x/sub/', 'y/'], // directory collides with flow
        ['x/sub/', 'z/'], // directory collides with directory
    ])('rejects dropping %s into %s', (source, target) => {
        mount();
        expect(dragOptions().canDrop!(drop([source!], target))).toBe(false);
    });

    it('adopts a successful move only when the server root is refreshed', async () => {
        let finishMove!: () => void;
        const pending = new Promise<void>((resolve) => { finishMove = resolve; });
        const view = mount({ onMoveNode: () => pending });
        let completion: unknown;
        act(() => {
            model.move('x/task', 'task');
            completion = dragOptions().onDropComplete!(drop(['x/task'], null));
        });
        expect(model.getItem('x/task')).not.toBeNull();
        expect(model.getItem('task')).toBeNull();
        await act(async () => {
            finishMove();
            await completion;
        });
        expect(model.getItem('x/task')).not.toBeNull();
        expect(model.getItem('task')).toBeNull();
        const refreshedRoot = { ...root, children: [
            { ...root.children[0], children: root.children[0].children.filter((child) => child.path !== '_flows/x/task/flow.yaml') },
            ...root.children.slice(1), node('FLOW', 'task'),
        ] };
        view.rerender(<OfflineRepoTree {...view.props} root={refreshedRoot} />);
        expect(model.getItem('x/task')).toBeNull();
        expect(model.getItem('task')).not.toBeNull();
        expect(view.props.onOpenFlow).not.toHaveBeenCalled();
    });

    it.each(['x/task', 'x/sub/'])('restores server paths immediately after optimistic movement of %s and retains them on failure', async (source) => {
        let rejectMove!: (error: Error) => void;
        const pending = new Promise<void>((_resolve, reject) => { rejectMove = reject; });
        const onMoveNode = vi.fn(() => pending);
        const onOpenFlow = vi.fn();
        const view = mount({ onMoveNode, onOpenFlow });
        const next = source.slice(2);
        const drag = dragOptions();
        expect(drag.canDrop!(drop([source], null))).toBe(true);
        act(() => model.getItem(source)!.select());
        const opensBeforeMove = onOpenFlow.mock.calls.length;
        let completion: unknown;
        act(() => {
            // Trees moves before invoking onDropComplete; exercise that real mutation, not a stubbed reset.
            model.move(source, next);
            expect(model.getItem(source)).toBeNull();
            expect(model.getItem(next)).not.toBeNull();
            completion = drag.onDropComplete!(drop([source], null));
        });
        expect(onMoveNode).toHaveBeenCalledTimes(1);
        expect(onMoveNode).toHaveBeenCalledWith(source, next);
        expect(model.getItem(source)).not.toBeNull();
        expect(model.getItem('x/sub/leaf')).not.toBeNull();
        expect(model.getItem(next)).toBeNull();
        expect(drag.canDrag!(['y/task'])).toBe(false);
        expect(drag.canDrop!(drop(['y/task'], null))).toBe(false);
        act(() => model.getItem('y/task')!.select());
        expect(view.props.onOpenFlow).toHaveBeenCalledTimes(opensBeforeMove);

        const rejection = expect(completion).rejects.toThrow('move failed');
        await act(async () => {
            rejectMove(new Error('move failed'));
            await rejection;
        });
        expect(model.getItem(source)).not.toBeNull();
        expect(model.getItem('x/sub/leaf')).not.toBeNull();
        expect(model.getItem(next)).toBeNull();
        expect(drag.canDrag!(['y/task'])).toBe(true);
        expect(drag.canDrop!(drop(['y/task'], null))).toBe(true);
    });

    it('skips resetPaths and refreshes row decoration when only flow metadata changes', () => {
        const view = mount({
            renderBadge: (item) => (item.scheduleState === 'ENABLED' ? { text: 'D' } : null),
        });
        const resetSpy = vi.spyOn(model, 'resetPaths');
        const setCompSpy = vi.spyOn(model, 'setComposition');

        const updatedRoot = {
            ...root,
            children: root.children.map((dir) => (
                dir.path !== '_flows/x'
                    ? dir
                    : {
                        ...dir,
                        children: dir.children.map((child) => (
                            child.path === '_flows/x/task/flow.yaml'
                                ? { ...child, scheduleState: 'ENABLED' as const, schedulePeriod: 'DAILY' as const }
                                : child
                        )),
                    }
            )),
        };

        view.rerender(<OfflineRepoTree {...view.props} root={updatedRoot} />);

        expect(resetSpy).not.toHaveBeenCalled();
        expect(setCompSpy).toHaveBeenCalled();
        expect(options.renderRowDecoration!({
            item: { path: 'x/task' } as never,
            row: {} as never,
        })).toEqual({ text: 'D' });
    });

    it('invokes onExpandDirectory when an unloaded directory with hasChildren=true expands and auto-expands serverSearchActive results', () => {
        const lazyRoot: OfflineRepoTreeNode = node('ROOT', '', [
            { ...node('DIRECTORY', 'lazy_dir', []), hasChildren: true },
        ]);
        const onExpandDirectory = vi.fn();
        const view = mount({ root: lazyRoot, onExpandDirectory });

        act(() => {
            directory('lazy_dir/').expand();
        });
        expect(onExpandDirectory).toHaveBeenCalledWith('_flows/lazy_dir');

        const searchResultRoot: OfflineRepoTreeNode = node('ROOT', '', [
            node('DIRECTORY', 'matched_dir', [node('FLOW', 'matched_dir/job_1')]),
        ]);
        view.rerender(
            <OfflineRepoTree
                {...view.props}
                dataKey="4:main:search"
                root={searchResultRoot}
                serverSearchActive
            />,
        );
        expect(directory('matched_dir/').isExpanded()).toBe(true);
    });

    it('re-invokes onExpandDirectory when a full refresh resets an already-expanded directory to unloaded', () => {
        const loadedRoot: OfflineRepoTreeNode = node('ROOT', '', [
            node('DIRECTORY', '01_ods', [node('FLOW', '01_ods/ods_extract')]),
            node('DIRECTORY', '04_ads', [node('FLOW', '04_ads/ads_report')]),
        ]);
        const onExpandDirectory = vi.fn();
        const view = mount({ root: loadedRoot, onExpandDirectory });

        act(() => {
            directory('01_ods/').expand();
            directory('04_ads/').expand();
        });
        expect(directory('01_ods/').isExpanded()).toBe(true);
        onExpandDirectory.mockClear();

        // Simulate refreshRepoTree replacing the tree with only revealPath's branch loaded
        const refreshedRoot: OfflineRepoTreeNode = node('ROOT', '', [
            { ...node('DIRECTORY', '01_ods', []), hasChildren: true },
            node('DIRECTORY', '04_ads', [node('FLOW', '04_ads/ads_report')]),
        ]);
        view.rerender(<OfflineRepoTree {...view.props} root={refreshedRoot} onExpandDirectory={onExpandDirectory} />);

        expect(directory('01_ods/').isExpanded()).toBe(true);
        expect(onExpandDirectory).toHaveBeenCalledWith('_flows/01_ods');
        expect(onExpandDirectory).not.toHaveBeenCalledWith('_flows/04_ads');
    });

    it('uses opaque sidebar background variables so middle-truncation markers do not bleed text', () => {
        mount();
        const style = rendererProps.style as Record<string, string> | undefined;
        expect(style?.['--trees-theme-sidebar-bg']).toBe('var(--color-bg-primary)');
        expect(style?.['--trees-theme-list-hover-bg']).not.toContain('rgba(');
        expect(style?.['--trees-theme-list-active-selection-bg']).not.toContain('rgba(');
    });

    it('clears imperative row title attributes on mouseout and on tree structure updates', () => {
        const view = mount();
        const wrapper = view.container.firstElementChild as HTMLElement;
        const fakeRow = document.createElement('div');
        fakeRow.dataset.type = 'item';
        fakeRow.setAttribute('aria-label', 'ods_extract_retail_to_hive');
        const label = document.createElement('span');
        label.dataset.itemSection = 'content';
        fakeRow.appendChild(label);
        wrapper.appendChild(fakeRow);

        fireEvent.mouseMove(label);
        expect(label.getAttribute('title')).toBe('ods_extract_retail_to_hive');

        fireEvent.mouseOut(label);
        expect(label.hasAttribute('title')).toBe(false);

        // Stationary pointer: even without mouseout, toggling a directory clears recycled titles
        fireEvent.mouseMove(label);
        expect(label.getAttribute('title')).toBe('ods_extract_retail_to_hive');
        act(() => {
            directory('x/').expand();
        });
        expect(label.hasAttribute('title')).toBe(false);
    });
});

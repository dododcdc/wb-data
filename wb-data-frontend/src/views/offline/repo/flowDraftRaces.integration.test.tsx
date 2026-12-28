import { act, cleanup, fireEvent, render, renderHook, screen } from '@testing-library/react';
import { AxiosError } from 'axios';
import { MemoryRouter } from 'react-router-dom';
import { TooltipProvider } from '../../../components/ui/tooltip';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from '../../../api/offline';
import type { OfflineFlowDocument as Doc } from '../../../api/offline';
import { setSelectedOfflineBranch } from '../../../utils/offlineBranchStore';
import { OfflineWorkbenchMainPanel } from '../OfflineWorkbenchMainPanel';
import { buildSaveFlowDocumentRequest } from '../draft/flowSaveTransaction';
import { readRecoverySnapshot, writeRecoverySnapshot } from '../draft/recoverySnapshotStore';
import { useFlowEditingSession } from '../draft/useFlowEditingSession';
import { useOfflineTreeMutations } from './useOfflineTreeMutations';
import { useOfflinePublishWorkflow } from './useOfflinePublishWorkflow';
import { useOfflineRepositoryWorkflow } from './useOfflineRepositoryWorkflow';

vi.mock('../canvas/FlowCanvas', () => ({ default: ({ flowDocument }: { flowDocument: Doc }) => <div>{sql(flowDocument)}</div> }));
vi.mock('../../../api/offline', async (importActual) => ({
    ...await importActual<typeof api>(),
    getOfflineFlowDocument: vi.fn(), saveOfflineFlowDocument: vi.fn(), moveOfflineFlow: vi.fn(),
    getOfflineFlowCommitStatus: vi.fn(), commitOfflineRepo: vi.fn(), commitOfflineCurrentFlow: vi.fn(),
    pushOfflineCurrentFlow: vi.fn(), getOfflineRepoStatus: vi.fn(),
}));

const A = '_flows/old_en/flow.yaml';
const B = '_flows/new_en/flow.yaml';
const C = '_flows/c/flow.yaml';
const key = (path: string) => `wb-data:offline-recovery:1:main:${path}`;
const sql = (doc?: Doc | null) => doc?.stages[0].nodes[0].scriptContent;
const ids = (doc?: Doc | null) => doc?.stages.flatMap(s => s.nodes.map(n => n.taskId));
const get = vi.mocked(api.getOfflineFlowDocument);
const put = vi.mocked(api.saveOfflineFlowDocument);
const move = vi.mocked(api.moveOfflineFlow);
const showFeedback = vi.fn();
const done = async () => {};
const conflict = () => Object.assign(new AxiosError('conflict'), { response: { status: 409 } });
function deferred() {
    const ctor = Promise as unknown as { withResolvers(): { promise: Promise<Doc>; resolve: (doc: Doc) => void; reject: (error: Error) => void } };
    return ctor.withResolvers();
}
function doc(path = A, content = 'server', groupId = 1): Doc {
    const flowId = path.split('/')[1];
    return {
        groupId, path, flowId, namespace: 'dev', documentHash: `hash-${flowId}`, documentUpdatedAt: 10,
        runtimeTimezone: 'Asia/Shanghai', layout: {}, edges: [],
        stages: [{ stageId: 'main', parallel: false, nodes: [
            { taskId: 'n1', kind: 'SQL', scriptContent: content, scriptPath: `scripts/${flowId}/sub/q.sql`, dataSourceId: 1, dataSourceType: 'MYSQL' },
            { taskId: 'n2', kind: 'TRANSFER', transfer: {
                source: { dataSourceId: 1, dataSourceType: 'MYSQL', database: 'db', table: 'src' },
                target: { dataSourceId: 2, dataSourceType: 'MYSQL', database: 'db', table: 'dst', writeMode: 'append', preSql: [], postSql: [] },
                fieldMappings: [{ kind: 'source_field', source: 'id', target: 'id' }], partitions: [],
            } },
        ] }],
    };
}
function seed(content: string) {
    writeRecoverySnapshot(1, A, { document: doc(A, content), baseDocumentHash: 'old', baseDocumentUpdatedAt: 1,
        updatedAt: 2, selectedNodeId: null, selectedTaskIds: [] });
    return localStorage.getItem(key(A));
}
function useWorkspace(groupId: number) {
    const flow = useFlowEditingSession({ groupId, loadScheduleSnapshot: done, refreshRepoStatus: done, showFeedback });
    const tree = useOfflineTreeMutations({ ...flow, groupId, showFeedback, refreshRepoTree: done, resolveTreeNode: () => null });
    const repo = useOfflineRepositoryWorkflow({ groupId, canManageBranches: true, showFeedback });
    const publish = useOfflinePublishWorkflow({ ...flow, groupId, currentBranch: flow.sessionBranch, showFeedback, isGroupAdmin: true, activeRollbackIssues: {},
        commitRepository: repo.commitRepo, refreshRemoteStatus: done, refreshRepoStatus: done, refreshDeployment: vi.fn(),
        setRebuildDialogOpen: vi.fn() });
    return { ...flow, ...tree, ...publish, refreshRepoForCommit: repo.refreshRepoStatus };
}
async function setup(edit = true) {
    const { result, rerender, unmount } = renderHook(useWorkspace, { initialProps: 1 });
    const current = () => result.current;
    const open = (path: string) => current().openFlowDocument(path, { canLeaveDirty: true });
    await act(async () => { await open(A); });
    function change(value: string) {
        act(() => current().openNodeEditor('n1'));
        act(() => { current().saveNodeEditorDraft(value); });
    }
    if (edit) change('local');
    function rename() {
        act(() => {
            current().openRenameFlowDialogFromContext({ path: A, name: 'old_en', kind: 'FLOW' } as api.OfflineRepoTreeNode);
            current().setRenameFlowName('new_en');
        });
        let run!: Promise<void>;
        act(() => { run = current().handleRenameFlow(); });
        return run;
    }
    function flush() {
        let save!: Promise<boolean>;
        act(() => { save = current().flushDraftNow(); });
        return save;
    }
    function incomplete() {
        const transfer = current().flowDocument!.stages[0].nodes[1].transfer!;
        act(() => { current().openNodeEditor('n2'); });
        act(() => { current().stageNodeEditorDraft('', undefined, undefined, undefined, { ...transfer, fieldMappings: [] }, false); current().setNodeEditorOpen(false); });
    }
    function panel() {
        const f = current();
        return <MemoryRouter><TooltipProvider><OfflineWorkbenchMainPanel {...f} groupId={1} branch="main" canWrite canConfigureParameters
            dirty={f.isDirty} commitDirty={false} staleDraft={!!f.staleDraft} nodeIssues={{}} nodeStatuses={{}} deploymentConfig={null}
            onSelectAllNodes={vi.fn()} onOpenFlowCommitDialog={vi.fn()} onOpenScheduleDialog={vi.fn()} onOpenDependencyDialog={vi.fn()}
            onOpenParameterDialog={vi.fn()} onExecute={vi.fn()} onOpenExecutionDialog={vi.fn()} onOpenVersions={vi.fn()}
            onDiscardStaleDraft={f.discardStaleDraft} onRestoreStaleDraft={f.restoreStaleDraft} onNodesChange={f.updateCanvasNodes}
            onEdgesChange={f.updateCanvasEdges} onNodeLayoutCommit={f.commitCanvasLayout} onSelectNode={f.setSelectedNodeId}
            onToggleTaskSelection={vi.fn()} onReplaceTaskSelection={vi.fn()} onDoubleClickNode={f.openNodeEditor}
            onAddNode={f.addNode} onRenameNode={f.renameNode} /></TooltipProvider></MemoryRouter>;
    }
    async function finishRename() {
        const run = rename();
        await act(async () => { await run; });
    }
    return { current, rerender, unmount, open, change, rename, finishRename, flush, incomplete, panel };
}
const tick = (ms = 2600) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });
beforeEach(() => {
    vi.useFakeTimers();
    vi.resetAllMocks();
    get.mockImplementation(async (group, path) => doc(path, 'server', group));
    put.mockImplementation(async request => ({ ...doc(request.path), ...request, documentHash: 'saved', parameterBinding: null,
        stages: request.stages.map(s => ({ ...s, parallel: false })) }));
    vi.mocked(api.commitOfflineRepo).mockResolvedValue({ success: true, message: 'ok' });
    vi.mocked(api.getOfflineRepoStatus).mockResolvedValue({ gitInitialized: false } as api.OfflineRepoStatus);
});
afterEach(() => {
    cleanup(); vi.restoreAllMocks(); vi.useRealTimers();
    for (const k of Object.keys(localStorage)) if (k.startsWith('wb-data:offline-')) localStorage.removeItem(k);
});

describe('改名事务', () => {
    it('未裁决恢复稿原文不动，明确恢复后才能带稿改名', async () => {
        const raw = seed('local');
        const w = await setup(false);
        await w.finishRename();
        expect(move).not.toHaveBeenCalled();
        expect(put).not.toHaveBeenCalled();
        expect(localStorage.getItem(key(A))).toBe(raw);
        expect(w.current().renameFlowDialogOpen).toBe(true);
        expect(w.current().renameFlowError).toContain('冲突');
        act(() => w.current().restoreStaleDraft());
        await w.finishRename();
        expect(move).toHaveBeenCalledTimes(1);
        expect(sql(w.current().flowDocument)).toBe('local');
        expect(sql(readRecoverySnapshot(1, B)?.document)).toBe('local');
    });
    it.each(['409', 'timeout'])('等待在途 PUT：%s 取消改名且不补发', async mode => {
        const w = await setup();
        const d = deferred(); put.mockReturnValueOnce(d.promise);
        const save = w.flush(); const rename = w.rename();
        expect(w.current().draftPersistencePaused).toBe(true);
        if (mode === 'timeout') await tick(8100);
        else d.reject(conflict());
        await act(async () => { await rename; });
        expect(move).not.toHaveBeenCalled();
        expect(w.current().draftPersistencePaused).toBe(false);
        expect(w.current().renameFlowError).toContain(mode === '409' ? '冲突' : '长时间');
        expect(sql(w.current().flowDocument)).toBe('local');
        if (mode === '409') expect(sql(readRecoverySnapshot(1, A)?.document)).toBe('local');
        else await act(async () => { d.resolve(doc(A, 'local')); await save; });
        expect(move).not.toHaveBeenCalled();
    });
    it.each(['加载最新内容', '继续恢复稿'])('远端新增节点不静默覆盖：%s', async choice => {
        const w = await setup(); const b = doc(B);
        b.stages[0].nodes.push({ taskId: 'other', kind: 'SHELL' });
        get.mockResolvedValueOnce(b);
        await w.finishRename(); await tick();
        expect(put).not.toHaveBeenCalled();
        expect(sql(w.current().staleDraft?.snapshot.document)).toBe('local');
        expect(sql(readRecoverySnapshot(1, B)?.document)).toBe('local');
        render(w.panel()); fireEvent.click(screen.getByRole('button', { name: choice }));
        await tick();
        if (choice === '加载最新内容') {
            expect(ids(w.current().flowDocument)).toEqual(['n1', 'n2', 'other']); expect(put).not.toHaveBeenCalled();
        } else {
            expect(put.mock.calls[0][0].documentHash).toBe(b.documentHash);
            expect(put.mock.calls[0][0].stages[0].nodes[0].scriptContent).toBe('local');
        }
        expect(w.current().isDirty).toBe(false);
    });
    it.each(['throw', 'silent'])('旧键残留 previous，写 latest %s 不允许 move', async mode => {
        const w = await setup(); w.change('latest'); const raw = seed('previous');
        const original = Storage.prototype.setItem;
        vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, k, value) {
            if (k !== key(A)) return original.call(this, k, value);
            if (mode === 'throw') throw new DOMException('full', 'QuotaExceededError');
        });
        await w.finishRename();
        expect(move).not.toHaveBeenCalled(); expect(localStorage.getItem(key(A))).toBe(raw);
        expect(sql(w.current().flowDocument)).toBe('latest'); expect(w.current().draftPersistencePaused).toBe(false);
        expect(w.current().renameFlowError).toContain('备份失败');
    });
    it('新键配额失败保留旧键和当前画布并持久提示', async () => {
        const w = await setup(); const original = Storage.prototype.setItem;
        vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, k, value) {
            if (k === key(B)) throw new DOMException('full', 'QuotaExceededError');
            original.call(this, k, value);
        });
        await w.finishRename();
        expect(sql(readRecoverySnapshot(1, A)?.document)).toBe('local'); expect(sql(w.current().flowDocument)).toBe('local');
        expect(showFeedback).toHaveBeenLastCalledWith(expect.objectContaining({ detail: expect.stringContaining('原路径') }), 60000);
    });
    it('GET B 失败后重新打开 B，主面板恢复本地 SQL 再自动保存', async () => {
        const w = await setup(); get.mockRejectedValueOnce(new Error('offline'));
        await w.finishRename();
        expect(w.current().draftPersistencePaused).toBe(false);
        await act(async () => { await w.open(B); });
        const view = render(w.panel());
        expect(screen.getByRole('alert').textContent).toContain('本地恢复稿');
        fireEvent.click(screen.getByRole('button', { name: '继续恢复稿' }));
        view.rerender(w.panel()); expect(screen.getByText('local')).toBeTruthy(); expect(w.current().isDirty).toBe(true);
        await tick(); expect(put.mock.calls.map(([r]) => r.path)).toEqual([B]); expect(w.current().isDirty).toBe(false);
    });
    it.each([true, false])('C 取代 B 后旧路径不可写，C 成功=%s', async ok => {
        const w = await setup(); const b = deferred(); const c = deferred();
        get.mockReturnValueOnce(b.promise).mockReturnValueOnce(c.promise);
        const rename = w.rename(); await tick(0);
        let open!: Promise<boolean>; act(() => { open = w.open(C); });
        await act(async () => { b.resolve(doc(B)); await rename; });
        expect(w.current().draftPersistencePaused || !w.current().draftSession).toBe(true);
        await tick(); await act(async () => { expect(await w.current().flushDraftNow()).toBe(false); });
        await act(async () => { if (ok) c.resolve(doc(C)); else c.reject(new Error('offline')); await open; });
        if (ok) { expect(w.current().draftPersistencePaused).toBe(false); w.change('C edit'); }
        else await act(async () => { expect(await w.current().flushDraftNow()).toBe(false); });
        await tick(); expect(put.mock.calls.map(([r]) => r.path)).toEqual(ok ? [C] : []);
        expect(sql(readRecoverySnapshot(1, B)?.document)).toBe('local');
    });
    it('新增 SHELL 与 SQL 子目录归属新任务，外部路径不变', async () => {
        const w = await setup(); act(() => w.current().addNode('SHELL', { x: 20, y: 10 }));
        act(() => w.current().setDraftSession(s => {
            const next = structuredClone(s!);
            next.workingDraft.stages[0].nodes.push({ taskId: 'ext', kind: 'SHELL', scriptPath: '/opt/scripts/x.sh' },
                { taskId: 'foreign', kind: 'SQL', scriptPath: 'scripts/else/x.sql' });
            return next;
        }));
        await w.finishRename();
        const body = buildSaveFlowDocumentRequest(1, w.current().draftSession!);
        expect(body.stages[0].nodes.map(n => n.scriptPath)).toEqual(['scripts/new_en/sub/q.sql', undefined, 'scripts/new_en/shell_node_1.sh', '/opt/scripts/x.sh', 'scripts/else/x.sql']);
    });
    it('GET B 挂起时卸载，不回写快照或发迟到提示', async () => {
        const w = await setup(); const b = deferred(); get.mockReturnValueOnce(b.promise);
        const rename = w.rename(); await tick(0);
        const before = localStorage.getItem(key(B));
        w.unmount(); b.resolve(doc(B)); await rename;
        expect(localStorage.getItem(key(B))).toBe(before);
        expect(sql(readRecoverySnapshot(1, B)?.document)).toBe('local');
        expect(showFeedback).not.toHaveBeenCalled(); expect(put).not.toHaveBeenCalled();
    });
    it('切分支中断 GET B，旧基线稿可发现且迟到回包不抢新会话', async () => {
        const w = await setup(); const b = deferred(); get.mockReturnValueOnce(b.promise);
        const rename = w.rename(); await tick(0);
        const candidate = readRecoverySnapshot(1, B, 'main');
        expect(candidate?.baseDocumentHash).toBe('hash-old_en');
        expect(sql(candidate?.document)).toBe('local');
        expect(candidate?.document.stages[0].nodes[0].scriptPath).toBe('scripts/new_en/sub/q.sql');
        act(() => { setSelectedOfflineBranch(1, 'next'); w.current().resetAfterBranchSwitch(); });
        expect(w.current().draftPersistencePaused || w.current().renameFlowLoading).toBe(false);
        await act(async () => { await w.open(A); b.resolve(doc(B)); await rename; });
        expect(w.current().activeFlowPath).toBe(A);
        expect(readRecoverySnapshot(1, B, 'next')).toBeNull();
        expect(readRecoverySnapshot(1, B, 'main')).toEqual(candidate);
    });
    it('move 被拒绝后释放暂停，正常保存可重试', async () => {
        const w = await setup(); move.mockRejectedValueOnce(new Error('拒绝移动'));
        await w.finishRename(); expect(w.current().draftPersistencePaused).toBe(false);
        expect(w.current().renameFlowError).toBe('拒绝移动');
        await act(async () => { await w.current().flushDraftNow(); });
        expect(put.mock.calls.map(([r]) => r.path)).toEqual([A]);
    });
    it('切组后旧 finally 不释放新改名锁、不发旧提示', async () => {
        const w = await setup(); const b1 = deferred(); const b2 = deferred(); get.mockReturnValueOnce(b1.promise);
        const first = w.rename(); await tick(0);
        w.rerender(2); await act(async () => { await w.open(A); });
        get.mockReturnValueOnce(b2.promise); const second = w.rename(); await tick(0);
        await act(async () => { b1.resolve(doc(B)); await first; });
        expect(w.current().renameFlowLoading).toBe(true); expect(w.current().renameFlowInProgress).toBe(true);
        expect(w.current().draftPersistencePaused).toBe(true); expect(showFeedback).not.toHaveBeenCalled();
        expect(sql(readRecoverySnapshot(1, B)?.document)).toBe('local');
        await act(async () => { b2.resolve(doc(B, 'server', 2)); await second; });
        expect(w.current().renameFlowLoading || w.current().renameFlowInProgress || w.current().draftPersistencePaused).toBe(false);
    });
});

describe('保存事务', () => {
    it.each(['新增节点和边', '删除节点', '二次编辑 SQL'])('PUT 期间%s：保留最新结构并在下一轮落盘', async mode => {
        const w = await setup(); const d = deferred(); put.mockReturnValueOnce(d.promise); const save = w.flush();
        const edge = { source: 'n1', target: 'shell_node_1' };
        if (mode === '新增节点和边') act(() => {
            w.current().addNode('SHELL', { x: 50, y: 20 }); w.current().updateCanvasEdges([{ ...edge, id: 'e' }]);
        });
        else if (mode === '删除节点') act(() => w.current().updateCanvasNodes(w.current().canvasNodesRef.current.filter(n => n.id !== 'n2')));
        else w.change('v2');
        const expected = ids(w.current().flowDocument);
        await act(async () => { d.resolve(doc(A, 'local')); await save; });
        expect(ids(w.current().draftSession?.baseDocument)).toEqual(['n1', 'n2']);
        expect(sql(w.current().draftSession?.baseDocument)).toBe('local');
        expect(ids(w.current().flowDocument)).toEqual(expected);
        if (mode === '新增节点和边') expect(w.current().flowDocument?.edges).toEqual([edge]);
        if (mode === '二次编辑 SQL') expect(sql(w.current().flowDocument)).toBe('v2');
        expect(w.current().isDirty).toBe(true); expect(ids(readRecoverySnapshot(1, A)?.document)).toEqual(expected);
        await tick(); expect(put.mock.calls[1][0].stages[0].nodes.map(n => n.taskId)).toEqual(expected);
        if (mode === '二次编辑 SQL') expect(put.mock.calls[1][0].stages[0].nodes[0].scriptContent).toBe('v2');
        expect(w.current().isDirty).toBe(false);
    });
    it('稍后处理仍阻止自动保存和改名，重新裁决后才可写入', async () => {
        const w = await setup(); put.mockRejectedValueOnce(conflict());
        await act(async () => { await w.current().flushDraftNow(); });
        act(() => w.current().closeSaveConflict());
        await tick(); await w.finishRename();
        expect(put).toHaveBeenCalledTimes(1); expect(move).not.toHaveBeenCalled();
        expect(w.current().renameFlowError).toContain('保存冲突');
        act(() => w.current().reopenSaveConflict());
        await act(async () => { await w.current().overwriteSaveConflict(); });
        expect(put).toHaveBeenCalledTimes(2); expect(w.current().isDirty).toBe(false);
    });
    it('冲突覆盖 PUT 期间新增节点、SQL 和半成品均保留', async () => {
        const w = await setup(); put.mockRejectedValueOnce(conflict()); await act(async () => { await w.current().flushDraftNow(); });
        const d = deferred(); put.mockReturnValueOnce(d.promise); let save!: Promise<void>;
        act(() => { save = w.current().overwriteSaveConflict(); }); await tick(0); expect(put).toHaveBeenCalledTimes(2);
        act(() => w.current().addNode('SHELL', { x: 0, y: 0 })); w.change('after'); w.incomplete();
        await act(async () => { d.resolve(doc(A, 'local')); await save; });
        expect(ids(w.current().flowDocument)).toContain('shell_node_1'); expect(sql(w.current().flowDocument)).toBe('after');
        expect(readRecoverySnapshot(1, A)?.document.stages[0].nodes[1].transferDraftValid).toBe(false);
        expect(w.current().isDirty).toBe(true);
    });
    it.each(['200', '409'])('同路径切分支后旧 PUT %s 不污染新基线、冲突或计数', async status => {
        setSelectedOfflineBranch(1, 'a'); const w = await setup(); const old = deferred(); put.mockReturnValueOnce(old.promise); const save = w.flush();
        act(() => w.current().resetAfterBranchSwitch()); setSelectedOfflineBranch(1, 'b');
        get.mockResolvedValueOnce({ ...doc(), documentHash: 'hash-B' }); await act(async () => { await w.open(A); });
        w.change('edit b'); const next = deferred(); put.mockReturnValueOnce(next.promise); const second = w.flush();
        await act(async () => { if (status === '200') old.resolve({ ...doc(), documentHash: 'hash-A-old' }); else old.reject(conflict()); await save; });
        expect(w.current().draftSession?.baseDocument.documentHash).toBe('hash-B'); expect(w.current().saveConflictState).toBeNull();
        expect(w.current().savingFlow).toBe(true); expect(w.current().sessionBranch).toBe('b');
        expect(put.mock.calls.map(call => call[1])).toEqual([{ branch: 'a' }, { branch: 'b' }]);
        await act(async () => { next.resolve(doc(A, 'edit b')); await second; }); expect(w.current().savingFlow).toBe(false);
    });
    it('A → C → A 同分支同路径，旧回包不能接管重开后的 A', async () => {
        const w = await setup(); const d = deferred(); put.mockReturnValueOnce(d.promise); const save = w.flush();
        await act(async () => { await w.open(C); await w.open(A); });
        w.change('new');
        await act(async () => { d.resolve({ ...doc(A, 'local'), documentHash: 'old-response' }); await save; });
        expect(w.current().draftSession?.baseDocument.documentHash).toBe('hash-old_en');
        expect(sql(w.current().flowDocument)).toBe('new');
    });
    it('排队的第二笔 A 不会改存 C', async () => {
        const w = await setup(); const d = deferred(); put.mockReturnValueOnce(d.promise);
        const saves = [w.flush(), w.flush()]; await act(async () => { await w.open(C); }); w.change('edit c');
        await act(async () => { d.resolve(doc(A, 'local')); await Promise.all(saves); });
        expect(put.mock.calls.map(([r]) => r.path)).toEqual([A]); expect(w.current().draftSession?.baseDocument.documentHash).toBe('hash-c');
        expect(w.current().isDirty).toBe(true);
    });
    it('GET 发起后全局分支变化，保存与恢复键仍使用冻结分支', async () => {
        const w = await setup(false); const d = deferred(); get.mockReturnValueOnce(d.promise); setSelectedOfflineBranch(1, 'a');
        await act(async () => { const loading = w.current().openFlowDocument(C, { canLeaveDirty: true, branch: 'a' }); setSelectedOfflineBranch(1, 'b'); d.resolve(doc(C)); await loading; });
        w.change('foo'); act(() => { w.current().leaveCurrentFlow(); });
        expect(sql(readRecoverySnapshot(1, C, 'a')?.document)).toBe('foo'); expect(readRecoverySnapshot(1, C, 'b')).toBeNull();
        await act(async () => { await w.current().flushDraftNow(); }); expect(put.mock.calls[0][1]).toEqual({ branch: 'a' });
    });
    it('仓库保存并提交拒绝半成品，仅提交已保存内容仍可用', async () => {
        setSelectedOfflineBranch(1, 'main');
        vi.mocked(api.getOfflineRepoStatus).mockResolvedValue({ gitInitialized: true, branch: 'main' } as api.OfflineRepoStatus);
        const w = await setup();
        await act(async () => { await w.current().refreshRepoForCommit(); });
        w.incomplete();
        await act(async () => { await w.current().handleRepoCommit('save-and-commit'); });
        expect(api.commitOfflineRepo).not.toHaveBeenCalled(); expect(w.current().isDirty).toBe(true);
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({ detail: expect.stringContaining('仅提交已保存内容') }), 60000);
        render(w.panel()); expect(screen.getByText('有未完成的修改，补全后自动保存')).toBeTruthy();
        await act(async () => { await w.current().handleRepoCommit('saved-only'); }); expect(api.commitOfflineRepo).toHaveBeenCalledTimes(1);
    });
    it('任务保存并推送在 PUT 期间产生半成品时不提交、不推送', async () => {
        const w = await setup(); const d = deferred(); put.mockReturnValueOnce(d.promise); let run!: Promise<void>;
        act(() => { run = w.current().handleFlowCommitAndPush('save-and-commit'); }); w.incomplete();
        await act(async () => { d.resolve(doc(A, 'local')); await run; });
        expect(api.commitOfflineCurrentFlow).not.toHaveBeenCalled(); expect(api.pushOfflineCurrentFlow).not.toHaveBeenCalled();
        expect(showFeedback).toHaveBeenCalledWith(expect.objectContaining({ tone: 'error' }), 60000);
    });
});

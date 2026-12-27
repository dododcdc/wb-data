import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { OfflineFlowDocument } from '../../../api/offline';
import { getOfflineFlowCommitStatus, getOfflineFlowDocument, saveOfflineFlowDocument } from '../../../api/offline';
import type { TransferConfig } from '../transfer/transferTypes';
import { rebaseFlowDraftSession } from './flowDraftController';
import { readRecoverySnapshot } from './recoverySnapshotStore';
import { useFlowEditingSession } from './useFlowEditingSession';

vi.mock('../../../api/offline', async () => {
    const actual = await vi.importActual<typeof import('../../../api/offline')>('../../../api/offline');
    return {
        ...actual,
        getOfflineFlowDocument: vi.fn(),
        saveOfflineFlowDocument: vi.fn(),
        getOfflineFlowCommitStatus: vi.fn(),
    };
});

function makeDeferred<T>() {
    const ctor = Promise as unknown as { withResolvers<U>(): { promise: Promise<U>; resolve: (value: U) => void; reject: (reason?: unknown) => void } };
    return ctor.withResolvers<T>();
}

async function flushMicrotasks(times = 8) {
    for (let i = 0; i < times; i++) await Promise.resolve();
}

function clearStorageByPrefix(prefix: string) {
    for (const key of Object.keys(localStorage)) {
        if (key.startsWith(prefix)) localStorage.removeItem(key);
    }
}

const VALID_TRANSFER: TransferConfig = {
    source: { dataSourceId: 1, dataSourceType: 'MYSQL', database: 'db', table: 'src' },
    target: { dataSourceId: 2, dataSourceType: 'MYSQL', database: 'db', table: 'dst', writeMode: 'append', preSql: [], postSql: [] },
    fieldMappings: [{ kind: 'source_field', source: 'id', target: 'id' }],
    partitions: [],
};

function makeSqlDoc(path: string, scriptContent: string, overrides: Partial<OfflineFlowDocument> = {}): OfflineFlowDocument {
    return {
        groupId: 1,
        path,
        flowId: path.split('/').slice(-2, -1)[0] ?? 'demo',
        namespace: 'ns1',
        documentHash: 'hash-base',
        documentUpdatedAt: 10,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [{
            stageId: 'main',
            parallel: false,
            nodes: [{
                taskId: 'sql_1',
                kind: 'SQL',
                scriptPath: `scripts/${path.split('/').slice(-2, -1)[0]}/sql_1.sql`,
                scriptContent,
                dataSourceId: 1,
                dataSourceType: 'MYSQL',
            }],
        }],
        edges: [],
        layout: { sql_1: { x: 0, y: 0 } },
        ...overrides,
    };
}

function makeTransferDoc(path: string, transfer: TransferConfig, overrides: Partial<OfflineFlowDocument> = {}): OfflineFlowDocument {
    const doc = makeSqlDoc(path, '', overrides);
    return {
        ...doc,
        layout: { t1: { x: 0, y: 0 } },
        ...overrides,
        stages: overrides.stages ?? [{
            stageId: 'main',
            parallel: false,
            nodes: [{
                taskId: 't1',
                kind: 'TRANSFER',
                scriptPath: 'transfers/t1.json',
                scriptContent: '',
                transfer,
            }],
        }],
    };
}

function renderSessionHook(groupId = 1) {
    const showFeedback = vi.fn();
    return renderHook(({ gid }) => useFlowEditingSession({
        groupId: gid,
        loadScheduleSnapshot: vi.fn().mockResolvedValue(undefined),
        showFeedback,
        refreshRepoStatus: vi.fn().mockResolvedValue(undefined),
    }), { initialProps: { gid: groupId } });
}

beforeEach(() => {
    clearStorageByPrefix('wb-data:offline-recovery:');
    clearStorageByPrefix('wb-data:offline-branch:');
    vi.mocked(getOfflineFlowCommitStatus).mockReset();
    vi.mocked(getOfflineFlowDocument).mockReset();
    vi.mocked(saveOfflineFlowDocument).mockReset();
    vi.mocked(getOfflineFlowCommitStatus).mockResolvedValue({ groupId: 1, flowPath: '', dirty: false, ahead: false } as never);
});

afterEach(() => {
    cleanup();
    clearStorageByPrefix('wb-data:offline-recovery:');
    vi.useRealTimers();
});

describe('P0② rebase 保留本地未落盘 transferDraft（deferred PUT）', () => {
    it('未完成 transferDraft 关窗后 2s 自动保存 rebase 不抹掉本地草稿、写入恢复快照且不改动 baseDocument', async () => {
        vi.useFakeTimers();
        const path = '_flows/demo/flow.yaml';
        const baseTransfer: TransferConfig = {
            ...VALID_TRANSFER,
            target: { ...VALID_TRANSFER.target, preSql: null as unknown as string[], postSql: null as unknown as string[] },
        };
        const serverDoc = makeTransferDoc(path, baseTransfer);
        const halfDraft: TransferConfig = {
            ...baseTransfer,
            fieldMappings: [
                ...(baseTransfer.fieldMappings ?? []),
                { kind: 'static_value', target: '', value: '' },
            ],
        };
        const putDeferred = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDoc);
        vi.mocked(saveOfflineFlowDocument).mockImplementation(() => putDeferred.promise);

        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument(path);
        });
        expect(result.current.isDirty).toBe(false);

        act(() => {
            result.current.openNodeEditor('t1');
            result.current.stageNodeEditorDraft('', undefined, undefined, undefined, halfDraft, false);
            result.current.setNodeEditorOpen(false);
        });
        expect(result.current.isDirty).toBe(true);

        // fake timers 推进 2 秒触发关窗后的自动保存（不开新编辑器，nodeEditorOpen=false）
        await act(async () => {
            await vi.advanceTimersByTimeAsync(2100);
        });
        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
        expect(result.current.savingFlow).toBe(true);

        const serverResponse: OfflineFlowDocument = {
            ...serverDoc,
            documentHash: 'hash-server-after-save',
            documentUpdatedAt: 30,
        };
        await act(async () => {
            putDeferred.resolve(serverResponse);
            await flushMicrotasks();
        });
        await act(async () => {
            await vi.advanceTimersByTimeAsync(10);
        });

        const session = result.current.draftSession!;
        const workTransferNode = session.workingDraft.stages[0].nodes[0];
        const baseTransferNode = session.baseDocument.stages[0].nodes[0];
        expect(workTransferNode.transferDraft).toEqual(halfDraft);
        expect(workTransferNode.transferDraftValid).toBe(false);
        expect(result.current.isDirty).toBe(true);
        expect(session.baseDocument.documentHash).toBe('hash-server-after-save');
        expect(baseTransferNode.transfer).toEqual(baseTransfer);
        expect(baseTransferNode.transferDraft).toBeUndefined();

        const snapshot = readRecoverySnapshot(1, path);
        expect(snapshot).not.toBeNull();
        expect(snapshot?.document.stages[0].nodes[0].transferDraft).toEqual(halfDraft);

        // 可发送的 PUT 载荷未变时不能每 2s 无限空转 PUT
        await act(async () => {
            await vi.advanceTimersByTimeAsync(4500);
        });
        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
    });

    it('对照：完整有效的 transfer 修改正常提交到 transfer，保存后清掉 transferDraft 且 dirty 归零', async () => {
        const path = '_flows/demo/flow.yaml';
        const serverDoc = makeTransferDoc(path, VALID_TRANSFER);
        const completedTransfer: TransferConfig = {
            ...VALID_TRANSFER,
            fieldMappings: [{ kind: 'source_field', source: 'user_id', target: 'id' }],
        };
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(serverDoc);
        vi.mocked(saveOfflineFlowDocument).mockImplementation(async (request) => {
            const firstNode = request.stages[0]?.nodes[0];
            const sentTransfer = firstNode && 'transfer' in firstNode ? firstNode.transfer : undefined;
            return makeTransferDoc(
                request.path,
                sentTransfer ?? VALID_TRANSFER,
                { documentHash: 'hash-saved-valid', documentUpdatedAt: 50 },
            );
        });

        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument(path);
        });
        act(() => {
            result.current.openNodeEditor('t1');
            result.current.stageNodeEditorDraft('', undefined, undefined, completedTransfer, completedTransfer, true);
            result.current.setNodeEditorOpen(false);
        });
        let saved = false;
        await act(async () => {
            saved = await result.current.flushDraftNow();
        });
        expect(saved).toBe(true);
        expect(result.current.draftSession?.workingDraft.stages[0].nodes[0].transferDraft).toBeUndefined();
        expect(result.current.draftSession?.workingDraft.stages[0].nodes[0].transfer).toEqual(completedTransfer);
        expect(result.current.isDirty).toBe(false);
        expect(readRecoverySnapshot(1, path)).toBeNull();
    });

    it('单元层 rebaseFlowDraftSession 合并 latestSession 的未落盘 transferDraft 且不污染服务端 baseDocument', () => {
        const path = '_flows/demo/flow.yaml';
        const baseTransfer: TransferConfig = { ...VALID_TRANSFER };
        const halfDraft: TransferConfig = {
            ...baseTransfer,
            fieldMappings: [{ kind: 'static_value', target: 'half', value: 'x' }],
        };
        const baseDocument = makeTransferDoc(path, baseTransfer, { documentHash: 'hash-old' });
        const workingDraft = makeTransferDoc(path, baseTransfer, {
            documentHash: 'hash-old',
            stages: [{
                stageId: 'main',
                parallel: false,
                nodes: [{
                    taskId: 't1',
                    kind: 'TRANSFER',
                    scriptPath: 'transfers/t1.json',
                    scriptContent: '',
                    transfer: baseTransfer,
                    transferDraft: halfDraft,
                    transferDraftValid: false,
                }],
            }],
        });
        const baseSession = {
            path,
            baseDocument,
            workingDraft,
            selectedNodeId: 't1',
            selectedTaskIds: ['t1'],
            conflict: null,
        };
        const responseDoc = makeTransferDoc(path, baseTransfer, { documentHash: 'hash-new', documentUpdatedAt: 99 });
        const rebased = rebaseFlowDraftSession(baseSession.workingDraft, responseDoc, baseSession);
        expect(rebased.baseDocument.documentHash).toBe('hash-new');
        expect(rebased.baseDocument.stages[0].nodes[0].transferDraft).toBeUndefined();
        expect(rebased.workingDraft.stages[0].nodes[0].transferDraft).toEqual(halfDraft);
        expect(rebased.workingDraft.stages[0].nodes[0].transferDraftValid).toBe(false);
    });
});

describe('P1③ 保存并发串行与计数（deferred Promise 驱动真实状态流转）', () => {
    it('同一任务两笔手动并发保存串行执行：第一笔 resolve 而第二笔未 settle 时 isSaving 仍为 true，全部 settle 后归零', async () => {
        vi.useFakeTimers();
        const path = '_flows/demo/flow.yaml';
        const put1 = makeDeferred<OfflineFlowDocument>();
        const put2 = makeDeferred<OfflineFlowDocument>();
        const puts = [put1, put2];
        let inFlightHttp = 0;
        let maxInFlightHttp = 0;
        const sentHashes: string[] = [];

        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeSqlDoc(path, 'select 1'));
        vi.mocked(saveOfflineFlowDocument).mockImplementation((request) => {
            sentHashes.push(request.documentHash);
            const d = puts[sentHashes.length - 1];
            inFlightHttp += 1;
            maxInFlightHttp = Math.max(maxInFlightHttp, inFlightHttp);
            return d.promise.then(
                (value) => { inFlightHttp -= 1; return value; },
                (error) => { inFlightHttp -= 1; throw error; },
            );
        });

        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument(path);
        });
        act(() => {
            result.current.openNodeEditor('sql_1');
            result.current.saveNodeEditorDraft('select 2');
        });
        expect(result.current.isDirty).toBe(true);

        let firstPromise!: Promise<boolean>;
        act(() => {
            firstPromise = result.current.flushDraftNow();
        });
        await act(async () => { await flushMicrotasks(); });
        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
        expect(result.current.savingFlow).toBe(true);

        let secondPromise!: Promise<boolean>;
        act(() => {
            result.current.openNodeEditor('sql_1');
            result.current.updateNodeEditorContent('select 2 and 3');
            result.current.setNodeEditorOpen(false);
            secondPromise = result.current.flushDraftNow();
        });
        await act(async () => { await vi.advanceTimersByTimeAsync(10); });

        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
        expect(maxInFlightHttp).toBe(1);

        await act(async () => {
            put1.resolve(makeSqlDoc(path, 'select 2', { documentHash: 'hash-saved-1', documentUpdatedAt: 20 }));
            await firstPromise;
            await vi.advanceTimersByTimeAsync(20);
        });

        expect(result.current.savingFlow).toBe(true);
        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(2);
        expect(maxInFlightHttp).toBe(1);
        expect(sentHashes[1]).toBe('hash-saved-1');

        await act(async () => {
            put2.resolve(makeSqlDoc(path, 'select 2 and 3', { documentHash: 'hash-saved-2', documentUpdatedAt: 30 }));
            await secondPromise;
            await vi.advanceTimersByTimeAsync(20);
        });
        expect(result.current.savingFlow).toBe(false);
        expect(result.current.isDirty).toBe(false);
        expect(maxInFlightHttp).toBe(1);
    });

    it('自动保存定时器临界触发时并发手动 flush 不并发打出两笔旧 hash PUT（deferred 驱动）', async () => {
        vi.useFakeTimers();
        const path = '_flows/demo/flow.yaml';
        const put1 = makeDeferred<OfflineFlowDocument>();
        const put2 = makeDeferred<OfflineFlowDocument>();
        let callIndex = 0;
        let inFlightHttp = 0;
        let maxInFlightHttp = 0;
        vi.mocked(getOfflineFlowDocument).mockResolvedValue(makeSqlDoc(path, 'select 1'));
        vi.mocked(saveOfflineFlowDocument).mockImplementation(() => {
            const current = callIndex === 0 ? put1 : put2;
            callIndex += 1;
            inFlightHttp += 1;
            maxInFlightHttp = Math.max(maxInFlightHttp, inFlightHttp);
            return current.promise.then(
                (value) => { inFlightHttp -= 1; return value; },
                (error) => { inFlightHttp -= 1; throw error; },
            );
        });

        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument(path);
        });
        act(() => {
            result.current.openNodeEditor('sql_1');
            result.current.updateNodeEditorContent('select 42');
            result.current.setNodeEditorOpen(false);
        });

        await act(async () => {
            await vi.advanceTimersByTimeAsync(2050);
        });
        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);

        let manualFlush!: Promise<boolean>;
        act(() => {
            manualFlush = result.current.flushDraftNow();
        });
        await act(async () => { await vi.advanceTimersByTimeAsync(20); });

        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
        expect(maxInFlightHttp).toBe(1);
        expect(result.current.savingFlow).toBe(true);

        await act(async () => {
            put1.resolve(makeSqlDoc(path, 'select 42', { documentHash: 'hash-auto-1', documentUpdatedAt: 25 }));
            await manualFlush;
            await vi.advanceTimersByTimeAsync(20);
        });
        expect(saveOfflineFlowDocument).toHaveBeenCalledTimes(1);
        expect(maxInFlightHttp).toBe(1);
        expect(result.current.savingFlow).toBe(false);
    });
});

describe('五 openFlowDocument 序号分配（前置同步拒绝不得作废在途加载）', () => {
    it('A 加载期间调用会被脏守卫拒绝的 B：A 仍正常加载成功且 flowLoading 最终归 false', async () => {
        vi.useFakeTimers();
        const pathS = '_flows/s/flow.yaml';
        const pathA = '_flows/a/flow.yaml';
        const pathB = '_flows/b/flow.yaml';
        const getADeferred = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockImplementation((_groupId, path) => {
            if (path === pathA) return getADeferred.promise;
            return Promise.resolve(makeSqlDoc(path, 'select 1'));
        });

        const { result } = renderSessionHook();
        await act(async () => {
            await result.current.openFlowDocument(pathS);
        });
        act(() => {
            result.current.openNodeEditor('sql_1');
            result.current.saveNodeEditorDraft('select dirty local');
        });
        expect(result.current.isDirty).toBe(true);

        let openAPromise!: Promise<boolean>;
        act(() => {
            openAPromise = result.current.openFlowDocument(pathA, { force: true });
        });
        await act(async () => { await flushMicrotasks(); });
        expect(vi.mocked(getOfflineFlowDocument)).toHaveBeenCalledWith(1, pathA, { branch: 'main' });
        expect(result.current.flowLoading).toBe(true);

        let rejectedB = true;
        await act(async () => {
            rejectedB = await result.current.openFlowDocument(pathB);
        });
        expect(rejectedB).toBe(false);
        expect(vi.mocked(getOfflineFlowDocument)).not.toHaveBeenCalledWith(1, pathB, expect.anything());
        expect(result.current.flowLoading).toBe(true);

        await act(async () => {
            getADeferred.resolve(makeSqlDoc(pathA, 'select from A'));
            await openAPromise;
            await vi.advanceTimersByTimeAsync(10);
        });
        expect(result.current.draftSession?.path).toBe(pathA);
        expect(result.current.activeFlowPath).toBe(pathA);
        expect(result.current.flowLoading).toBe(false);
    });

    it('A 加载期间调用空路径 openFlowDocument：同步返回 false 且不作废在途 A', async () => {
        vi.useFakeTimers();
        const pathA = '_flows/a/flow.yaml';
        const getADeferred = makeDeferred<OfflineFlowDocument>();
        vi.mocked(getOfflineFlowDocument).mockImplementation((_groupId, path) => {
            if (path === pathA) return getADeferred.promise;
            return Promise.resolve(makeSqlDoc(path, 'select 1'));
        });
        const { result } = renderSessionHook();
        let openAPromise!: Promise<boolean>;
        act(() => {
            openAPromise = result.current.openFlowDocument(pathA);
        });
        await act(async () => { await flushMicrotasks(); });

        let blankResult = true;
        await act(async () => {
            blankResult = await result.current.openFlowDocument('   ');
        });
        expect(blankResult).toBe(false);

        let openedA = false;
        await act(async () => {
            getADeferred.resolve(makeSqlDoc(pathA, 'select from A'));
            openedA = await openAPromise;
            await vi.advanceTimersByTimeAsync(10);
        });
        expect(openedA).toBe(true);
        expect(result.current.draftSession?.path).toBe(pathA);
        expect(result.current.flowLoading).toBe(false);
    });
});

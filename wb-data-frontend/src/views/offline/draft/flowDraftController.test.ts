import { describe, expect, it } from 'vitest';
import {
    createFlowDraftSession,
    sameFlowBusinessContent,
    buildRecoverySnapshotFromSession,
    updateFlowDependencyDraft,
    forceOverwriteRebase,
    hasFlowDraftChanges,
    rebaseFlowDraftSession,
    resolveDraftConflict,
    updateFlowParameterBindingDraft,
    updateFlowScheduleDraft,
    type FlowDraftSession,
} from './flowDraftController';

function makeDocument(overrides?: Partial<FlowDraftSession['baseDocument']>) {
    return {
        groupId: 1,
        path: '_flows/example.yml',
        flowId: 'example',
        namespace: 'team.example',
        documentHash: 'base-hash',
        documentUpdatedAt: 100,
        stages: [],
        edges: [],
        layout: {},
        ...overrides,
    };
}

describe('recovery identity merge after rename', () => {
    it('仅迁移脚本目录和身份不算业务变化，脚本文件、SQL、时区、布局与依赖修改均算', () => {
        const a = makeDocument({ path: '_flows/中文/old/flow.yaml', stages: [{ stageId: 's', parallel: false,
            nodes: [{ taskId: 'q', kind: 'SQL', scriptContent: 'select 1', scriptPath: 'scripts/中文/old/sub/q.sql' }] }] });
        const b = { ...structuredClone(a), path: '_flows/中文/new/flow.yaml', flowId: 'new', namespace: 'new', documentHash: 'new', documentUpdatedAt: 1 };
        const q = b.stages[0].nodes[0];
        q.scriptPath = 'scripts/中文/new/sub/q.sql';
        expect(sameFlowBusinessContent(a, b)).toBe(true);
        expect(sameFlowBusinessContent(a, { ...b, runtimeTimezone: 'UTC' })).toBe(false);
        expect(sameFlowBusinessContent(a, { ...b, layout: { q: { x: 1, y: 2 } } })).toBe(false);
        expect(sameFlowBusinessContent(a, { ...b, dependencyConfig: { dependencies: [], failurePolicy: 'CONTINUE', crossGroupDependency: 'DENY' } })).toBe(false);
        q.scriptContent = 'select 2';
        expect(sameFlowBusinessContent(a, b)).toBe(false);
        q.scriptContent = 'select 1'; q.scriptPath = 'scripts/中文/new/q.sql';
        expect(sameFlowBusinessContent(a, b)).toBe(false);
    });
    const makeNodeStage = (scriptContent: string) => [{
        stageId: 'main',
        parallel: false,
        nodes: [{ taskId: 'node_1', kind: 'SHELL' as const, scriptPath: 'scripts/old/node_1.sh', scriptContent }],
    }];

    it('createFlowDraftSession 匹配恢复快照时身份字段以当前服务端文档为准、只恢复可编辑内容', () => {
        const serverDoc = makeDocument({
            path: '_flows/new_leaf/flow.yaml',
            flowId: 'new_leaf',
            namespace: 'team.renamed_ns',
            documentHash: 'server-hash-v2',
            documentUpdatedAt: 200,
            stages: makeNodeStage('select server'),
        });
        const snapshot = {
            document: makeDocument({
                path: '_flows/old_leaf/flow.yaml',
                flowId: 'old_leaf',
                namespace: 'team.old_ns',
                documentHash: 'server-hash-v2',
                documentUpdatedAt: 200,
                stages: makeNodeStage('select local unsaved'),
            }),
            baseDocumentHash: serverDoc.documentHash,
            baseDocumentUpdatedAt: serverDoc.documentUpdatedAt,
            selectedNodeId: 'node_1',
            selectedTaskIds: ['node_1'],
            updatedAt: 210,
        };

        const session = createFlowDraftSession({ path: serverDoc.path, serverDocument: serverDoc, snapshot });

        expect(session.conflict).toBeNull();
        expect(session.workingDraft.path).toBe('_flows/new_leaf/flow.yaml');
        expect(session.workingDraft.flowId).toBe('new_leaf');
        expect(session.workingDraft.namespace).toBe('team.renamed_ns');
        expect(session.workingDraft.stages[0].nodes[0].scriptContent).toBe('select local unsaved');
        expect(session.baseDocument.documentHash).toBe('server-hash-v2');
    });

    it('改名后基线哈希变化不伪造无冲突，用户选择恢复本地稿时 flowId/path/namespace 取服务端新文档且保留编辑内容', () => {
        const serverDoc = makeDocument({
            path: '_flows/new_leaf/flow.yaml',
            flowId: 'new_leaf',
            namespace: 'team.renamed_ns',
            documentHash: 'server-hash-after-rename',
            documentUpdatedAt: 300,
            stages: makeNodeStage('select server'),
        });
        const snapshot = {
            document: makeDocument({
                path: '_flows/旧中文名/flow.yaml',
                flowId: '旧中文名',
                namespace: 'team.old_ns',
                documentHash: 'old-server-hash',
                documentUpdatedAt: 100,
                stages: makeNodeStage('select local edit'),
            }),
            baseDocumentHash: 'old-server-hash',
            baseDocumentUpdatedAt: 100,
            selectedNodeId: 'node_1',
            selectedTaskIds: ['node_1'],
            updatedAt: 250,
        };

        const opened = createFlowDraftSession({ path: serverDoc.path, serverDocument: serverDoc, snapshot });
        expect(opened.conflict?.kind).toBe('stale-recovery');
        expect(opened.workingDraft.flowId).toBe('new_leaf');

        const restored = resolveDraftConflict(opened, 'restore-local');
        expect(restored.conflict).toBeNull();
        expect(restored.workingDraft.path).toBe('_flows/new_leaf/flow.yaml');
        expect(restored.workingDraft.flowId).toBe('new_leaf');
        expect(restored.workingDraft.namespace).toBe('team.renamed_ns');
        expect(restored.workingDraft.groupId).toBe(serverDoc.groupId);
        expect(restored.workingDraft.stages[0].nodes[0].scriptContent).toBe('select local edit');
        expect(restored.baseDocument.flowId).toBe('new_leaf');
        expect(hasFlowDraftChanges(restored)).toBe(true);
    });
});

describe('dependency drafts', () => {
    it('stages, snapshots and restores dependency settings without mutating the base', () => {
        const document = makeDocument();
        const session = createFlowDraftSession({ path: document.path, serverDocument: document, snapshot: null });
        const config = {
            dependencies: [{ groupId: 2, flowId: 'upstream' }],
            failurePolicy: 'PAUSE' as const,
            crossGroupDependency: 'DENY' as const,
        };
        const next = updateFlowDependencyDraft(session, config);
        expect(hasFlowDraftChanges(next)).toBe(true);
        expect(session.workingDraft.dependencyConfig).toBeUndefined();
        expect(next.baseDocument.dependencyConfig).toBeUndefined();
        config.dependencies[0].flowId = 'changed';
        expect(next.workingDraft.dependencyConfig?.dependencies[0].flowId).toBe('upstream');
        const snapshot = buildRecoverySnapshotFromSession(next, 200);
        const restored = createFlowDraftSession({ path: document.path, serverDocument: document, snapshot });
        expect(restored.workingDraft.dependencyConfig).toEqual(next.workingDraft.dependencyConfig);
        snapshot.document.dependencyConfig!.dependencies[0].flowId = 'changed again';
        expect(restored.workingDraft.dependencyConfig?.dependencies[0].flowId).toBe('upstream');
        expect(hasFlowDraftChanges(rebaseFlowDraftSession(next.workingDraft, next.workingDraft, next))).toBe(false);
    });

    it('ignores reference ordering but tracks each policy change', () => {
        const document = makeDocument({ dependencyConfig: {
            dependencies: [{ groupId: 1, flowId: 'a' }, { groupId: 2, flowId: 'a' }],
            failurePolicy: 'CONTINUE', crossGroupDependency: 'ALLOW',
        } });
        const session = createFlowDraftSession({ path: document.path, serverDocument: document, snapshot: null });
        session.workingDraft.dependencyConfig!.dependencies.reverse();
        expect(hasFlowDraftChanges(session)).toBe(false);
        expect(hasFlowDraftChanges(updateFlowDependencyDraft(session, { ...document.dependencyConfig!, failurePolicy: 'PAUSE' }))).toBe(true);
        expect(hasFlowDraftChanges(updateFlowDependencyDraft(session, { ...document.dependencyConfig!, crossGroupDependency: 'DENY' }))).toBe(true);
    });
});

describe('forceOverwriteRebase', () => {
    it('refreshes base metadata while preserving the current working draft', () => {
        const session: FlowDraftSession = {
            path: '_flows/example.yml',
            baseDocument: makeDocument(),
            workingDraft: makeDocument({
                documentHash: 'draft-hash',
                documentUpdatedAt: 90,
                stages: [{ stageId: 'stage-1', parallel: false, nodes: [] }],
            }),
            selectedNodeId: 'node-1',
            selectedTaskIds: ['node-1'],
            conflict: {
                kind: 'stale-recovery',
                snapshot: {
                    document: makeDocument(),
                    baseDocumentHash: 'old-hash',
                    baseDocumentUpdatedAt: 10,
                    selectedNodeId: 'node-1',
                    selectedTaskIds: ['node-1'],
                    updatedAt: 11,
                },
            },
        };

        const latestServer = makeDocument({
            documentHash: 'server-hash',
            documentUpdatedAt: 200,
        });

        const next = forceOverwriteRebase(session, latestServer);

        expect(next.baseDocument.documentHash).toBe('server-hash');
        expect(next.baseDocument.documentUpdatedAt).toBe(200);
        expect(next.workingDraft.documentHash).toBe('draft-hash');
        expect(next.workingDraft.stages).toEqual([{ stageId: 'stage-1', parallel: false, nodes: [] }]);
        expect(next.selectedNodeId).toBe('node-1');
        expect(next.selectedTaskIds).toEqual(['node-1']);
        expect(next.conflict).toBeNull();
    });
});

describe('rebaseFlowDraftSession', () => {
    it('同一节点逐字段吸收服务端规范化值，保留改过的数据源、Hive 参数、时区和选中状态', () => {
        const sent = makeDocument({ runtimeTimezone: 'UTC', stages: [{ stageId: 'sql', parallel: false,
            nodes: [{ kind: 'HIVE_SQL', taskId: 'q', dataSourceId: 1, hiveConf: { a: '1' }, scriptContent: 'v1' }] }] });
        const server = structuredClone(sent);
        server.stages[0].nodes[0].scriptContent = 'normalized';
        const latest = createFlowDraftSession({ path: sent.path, serverDocument: sent, snapshot: null });
        latest.selectedNodeId = 'q';
        latest.workingDraft.runtimeTimezone = 'Asia/Shanghai';
        Object.assign(latest.workingDraft.stages[0].nodes[0], { dataSourceId: 2, hiveConf: { b: '2' } });
        const merged = rebaseFlowDraftSession(sent, server, latest);
        expect(merged.workingDraft.stages[0].nodes[0]).toMatchObject({ scriptContent: 'normalized', dataSourceId: 2, hiveConf: { b: '2' } });
        expect(merged.workingDraft.runtimeTimezone).toBe('Asia/Shanghai');
        expect(merged.selectedNodeId).toBe('q');
        expect(merged.baseDocument).toEqual(server);
    });
    it('refreshes server baseline while keeping the latest local stage structure and selection', () => {
        const session: FlowDraftSession = {
            path: '_flows/example.yml',
            baseDocument: makeDocument(),
            workingDraft: makeDocument({
                documentHash: 'draft-hash',
                documentUpdatedAt: 90,
                stages: [{ stageId: 'stage-1', parallel: false, nodes: [] }],
            }),
            selectedNodeId: 'node-1',
            selectedTaskIds: ['node-1'],
            conflict: {
                kind: 'stale-recovery',
                snapshot: {
                    document: makeDocument(),
                    baseDocumentHash: 'old-hash',
                    baseDocumentUpdatedAt: 10,
                    selectedNodeId: 'node-1',
                    selectedTaskIds: ['node-1'],
                    updatedAt: 11,
                },
            },
        };

        const savedDocument = makeDocument({
            documentHash: 'saved-hash',
            documentUpdatedAt: 300,
            stages: [{ stageId: 'saved-stage', parallel: false, nodes: [] }],
        });

        const next = rebaseFlowDraftSession(session.workingDraft, savedDocument, session);

        expect(next.baseDocument.documentHash).toBe('saved-hash');
        expect(next.workingDraft.documentHash).toBe('saved-hash');
        expect(next.baseDocument.stages).toEqual(savedDocument.stages);
        expect(next.workingDraft.stages).toEqual(session.workingDraft.stages);
        expect(next.selectedNodeId).toBe('node-1');
        expect(next.selectedTaskIds).toEqual(['node-1']);
        expect(next.conflict).toBeNull();
    });

    it('treats backend-normalized stageId, parallel flag, and transfer scriptContent null as clean after rebase', () => {
        const sent = makeDocument({
            stages: [{
                stageId: 'main',
                parallel: false,
                nodes: [
                    { taskId: 'hive_sql_node_1', kind: 'HIVE_SQL', scriptPath: 'scripts/h.sql', scriptContent: 'SELECT 1', dataSourceId: 6, dataSourceType: 'HIVE' },
                    { taskId: 'transfer_node_1', kind: 'TRANSFER', scriptPath: 'transfers/t.json', scriptContent: '' },
                ],
            }],
            edges: [{ source: 'hive_sql_node_1', target: 'transfer_node_1' }],
        });
        const server = makeDocument({
            documentHash: 'saved-hash',
            documentUpdatedAt: 200,
            stages: [
                {
                    stageId: 'flow_dag',
                    parallel: true,
                    nodes: [
                        { taskId: 'transfer_node_1', kind: 'TRANSFER', scriptPath: 'transfers/t.json', scriptContent: null as unknown as string },
                        { taskId: 'hive_sql_node_1', kind: 'HIVE_SQL', scriptPath: 'scripts/h.sql', scriptContent: 'SELECT 1', dataSourceId: 6, dataSourceType: 'HIVE' },
                    ],
                },
            ],
            edges: [{ source: 'hive_sql_node_1', target: 'transfer_node_1' }],
        });
        const latest = createFlowDraftSession({ path: sent.path, serverDocument: sent, snapshot: null });
        const merged = rebaseFlowDraftSession(sent, server, latest);
        expect(hasFlowDraftChanges(merged)).toBe(false);
    });
});

describe('Flow parameter binding draft', () => {
    it('marks a parameter binding change as an unsaved Flow change', () => {
        const session = createFlowDraftSession({
            path: '_flows/example.yml',
            serverDocument: makeDocument(),
            snapshot: null,
        });

        const next = updateFlowParameterBindingDraft(session, {
            parameterGroupId: 8,
            code: 'daily_common',
            name: '日常公共参数',
            boundVersion: 2,
            currentVersion: 2,
            status: 'CURRENT',
            definitions: [],
        });

        expect(hasFlowDraftChanges(next)).toBe(true);
        expect(next.workingDraft.parameterBinding).toMatchObject({
            parameterGroupId: 8,
            code: 'daily_common',
            boundVersion: 2,
        });
    });
});

describe('Flow schedule draft', () => {
    it('keeps the Flow runtime timezone fixed and applies it to the schedule', () => {
        const session = createFlowDraftSession({
            path: '_flows/example.yml',
            serverDocument: makeDocument({ runtimeTimezone: 'Asia/Shanghai' }),
            snapshot: null,
        });

        const next = updateFlowScheduleDraft(session, {
            cron: '0 2 * * *',
            timezone: 'Asia/Singapore',
            enabled: true,
            period: 'DAILY',
        });

        expect(next.workingDraft.runtimeTimezone).toBe('Asia/Shanghai');
        expect(next.workingDraft.schedule?.timezone).toBe('Asia/Shanghai');
    });

    it('marks schedule retry changes as dirty and normalizes disabled retry values', () => {
        const session = createFlowDraftSession({
            path: '_flows/example.yml',
            serverDocument: makeDocument({
                runtimeTimezone: 'Asia/Shanghai',
                schedule: {
                    cron: '0 2 * * *',
                    timezone: 'Asia/Shanghai',
                    enabled: true,
                    period: 'DAILY',
                    retryEnabled: false,
                    retryCount: null,
                    retryIntervalMinutes: null,
                },
            }),
            snapshot: null,
        });

        const disabledWithStaleValues = updateFlowScheduleDraft(session, {
            cron: '0 2 * * *',
            timezone: 'Asia/Shanghai',
            enabled: true,
            period: 'DAILY',
            retryEnabled: false,
            retryCount: 3,
            retryIntervalMinutes: 5,
        });
        expect(hasFlowDraftChanges(disabledWithStaleValues)).toBe(false);

        const enabledRetry = updateFlowScheduleDraft(session, {
            cron: '0 2 * * *',
            timezone: 'Asia/Shanghai',
            enabled: true,
            period: 'DAILY',
            retryEnabled: true,
            retryCount: 3,
            retryIntervalMinutes: 5,
        });
        expect(hasFlowDraftChanges(enabledRetry)).toBe(true);
    });
});

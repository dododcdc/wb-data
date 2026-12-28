import type { FlowParameterBinding, OfflineFlowDependencySettings, OfflineFlowDocument, OfflineFlowSchedule } from '../../../api/offline';
import type { TransferConfig } from '../transfer/transferTypes';

import { buildFlowDocumentSignature } from '../canvas/flowCanvasState';
import { cloneHiveConfRecord } from '../editor/hiveConf';
import type { RecoverySnapshot } from './recoverySnapshotStore';

export interface DraftConflict {
    kind: 'stale-recovery';
    snapshot: RecoverySnapshot;
}

export interface FlowDraftSession {
    path: string;
    baseDocument: OfflineFlowDocument;
    workingDraft: OfflineFlowDocument;
    selectedNodeId: string | null;
    selectedTaskIds: string[];
    conflict: DraftConflict | null;
}

export interface PendingNodeEditorDraft {
    taskId: string;
    scriptContent: string;
    dataSourceId?: number;
    dataSourceType?: string;
    transfer?: TransferConfig;
    transferDraft?: TransferConfig;
    transferDraftValid?: boolean;
    hiveConf?: Record<string, string>;
}

function cloneDocument(document: OfflineFlowDocument): OfflineFlowDocument {
    return {
        ...document,
        stages: document.stages.map((stage) => ({
            ...stage,
            nodes: stage.nodes.map((node) => ({
                ...node,
                ...(node.hiveConf ? { hiveConf: cloneHiveConfRecord(node.hiveConf) } : {}),
            })),
        })),
        edges: document.edges.map((edge) => ({ ...edge })),
        layout: Object.fromEntries(
            Object.entries(document.layout).map(([taskId, position]) => [taskId, { ...position }]),
        ),
        schedule: document.schedule ? { ...document.schedule } : undefined,
        dependencyConfig: document.dependencyConfig ? {
            ...document.dependencyConfig,
            dependencies: document.dependencyConfig.dependencies.map((ref) => ({ ...ref })),
        } : undefined,
        parameterBinding: document.parameterBinding ? {
            ...document.parameterBinding,
            definitions: document.parameterBinding.definitions.map((definition) => ({ ...definition })),
            bindings: document.parameterBinding.bindings?.map((item) => ({
                ...item,
                definitions: item.definitions.map((d) => ({ ...d })),
            })),
        } : document.parameterBinding,
    };
}

function mergeRecoveryDocumentWithServerIdentity(
    serverDocument: OfflineFlowDocument,
    snapshotDocument: OfflineFlowDocument,
): OfflineFlowDocument {
    // 恢复稿只恢复用户可编辑内容；path/flowId/namespace/groupId 等身份以当前服务端文档为准。
    return {
        ...cloneDocument(snapshotDocument),
        groupId: serverDocument.groupId,
        path: serverDocument.path,
        flowId: serverDocument.flowId,
        namespace: serverDocument.namespace,
        documentHash: serverDocument.documentHash,
        documentUpdatedAt: serverDocument.documentUpdatedAt,
    };
}

export function createFlowDraftSession(args: {
    path: string;
    serverDocument: OfflineFlowDocument;
    snapshot: RecoverySnapshot | null;
}): FlowDraftSession {
    const { path, serverDocument, snapshot } = args;
    const matchingSnapshot =
        snapshot &&
        !snapshot.requiresConfirmation &&
        snapshot.baseDocumentHash === serverDocument.documentHash &&
        snapshot.baseDocumentUpdatedAt === serverDocument.documentUpdatedAt;

    return {
        path,
        baseDocument: cloneDocument(serverDocument),
        workingDraft: matchingSnapshot
            ? mergeRecoveryDocumentWithServerIdentity(serverDocument, snapshot.document)
            : cloneDocument(serverDocument),
        selectedNodeId: matchingSnapshot ? snapshot.selectedNodeId : null,
        selectedTaskIds: matchingSnapshot ? [...snapshot.selectedTaskIds] : [],
        conflict:
            snapshot && !matchingSnapshot
                ? {
                      kind: 'stale-recovery',
                      snapshot,
                  }
                : null,
    };
}

export function updateFlowDraftDocument(
    session: FlowDraftSession,
    updater: (draft: OfflineFlowDocument) => void,
): FlowDraftSession {
    const nextDraft = cloneDocument(session.workingDraft);
    updater(nextDraft);
    return { ...session, workingDraft: nextDraft };
}

export function replaceFlowDraftWorkingDocument(
    session: FlowDraftSession,
    document: OfflineFlowDocument,
): FlowDraftSession {
    return {
        ...session,
        workingDraft: cloneDocument(document),
    };
}

export function flushNodeEditorDraft(
    session: FlowDraftSession,
    input: PendingNodeEditorDraft,
): FlowDraftSession {
    return updateFlowDraftDocument(session, (draft) => {
        draft.stages.forEach((stage) => {
            stage.nodes = stage.nodes.map((node) => {
                if (node.taskId !== input.taskId) {
                    return node;
                }
                const nextNode = {
                    ...node,
                    scriptContent: (node.scriptContent ?? '') === input.scriptContent ? node.scriptContent : input.scriptContent,
                    ...(input.dataSourceId !== undefined ? { dataSourceId: input.dataSourceId } : {}),
                    ...(input.dataSourceType !== undefined ? { dataSourceType: input.dataSourceType } : {}),
                    ...(input.transfer !== undefined ? { transfer: input.transfer } : {}),
                };
                if (input.transferDraftValid === true) {
                    delete nextNode.transferDraft;
                    delete nextNode.transferDraftValid;
                } else if (input.transferDraftValid === false) {
                    nextNode.transferDraft = input.transferDraft;
                    nextNode.transferDraftValid = false;
                }
                if (Object.prototype.hasOwnProperty.call(input, 'hiveConf')) {
                    const nextHiveConf = node.kind === 'HIVE_SQL' ? cloneHiveConfRecord(input.hiveConf) : undefined;
                    if (nextHiveConf) {
                        nextNode.hiveConf = nextHiveConf;
                    } else {
                        delete nextNode.hiveConf;
                    }
                }
                return nextNode;
            });
        });
    });
}

export function hasFlowDraftChanges(session: FlowDraftSession) {
    return buildFlowDocumentSignature(session.workingDraft) !== buildFlowDocumentSignature(session.baseDocument);
}

export function buildRecoverySnapshotFromSession(session: FlowDraftSession, updatedAt: number): RecoverySnapshot {
    return {
        document: cloneDocument(session.workingDraft),
        baseDocumentHash: session.baseDocument.documentHash,
        baseDocumentUpdatedAt: session.baseDocument.documentUpdatedAt,
        selectedNodeId: session.selectedNodeId,
        selectedTaskIds: [...session.selectedTaskIds],
        updatedAt,
    };
}

export function prepareSessionForLeave(
    session: FlowDraftSession,
    pendingEditor: PendingNodeEditorDraft | null,
    updatedAt: number,
) {
    const nextSession = pendingEditor ? flushNodeEditorDraft(session, pendingEditor) : session;

    return {
        nextSession,
        snapshot: hasFlowDraftChanges(nextSession) ? buildRecoverySnapshotFromSession(nextSession, updatedAt) : null,
    };
}

export function resolveDraftConflict(
    session: FlowDraftSession,
    strategy: 'restore-local' | 'load-server',
): FlowDraftSession {
    if (!session.conflict) return session;

    return strategy === 'restore-local'
        ? {
              ...session,
              workingDraft: mergeRecoveryDocumentWithServerIdentity(session.baseDocument, session.conflict.snapshot.document),
              selectedNodeId: session.conflict.snapshot.selectedNodeId,
              selectedTaskIds: [...session.conflict.snapshot.selectedTaskIds],
              conflict: null,
          }
        : {
              ...session,
              workingDraft: cloneDocument(session.baseDocument),
              selectedNodeId: null,
              selectedTaskIds: [],
              conflict: null,
          };
}

export function forceOverwriteRebase(
    session: FlowDraftSession,
    serverDocument: OfflineFlowDocument,
): FlowDraftSession {
    return {
        ...session,
        baseDocument: cloneDocument(serverDocument),
        workingDraft: cloneDocument(session.workingDraft),
        selectedNodeId: session.selectedNodeId,
        selectedTaskIds: [...session.selectedTaskIds],
        conflict: null,
    };
}

// 文档字段是 JSON 值。对象键顺序不代表编辑，数组顺序（特别是 stage / 节点）有意义。
function equalField(a: unknown, b: unknown): boolean {
    if (a === b) return true;
    if (!a || !b || typeof a !== 'object' || typeof b !== 'object') return false;
    if (Array.isArray(a) !== Array.isArray(b)) return false;
    const keys = Object.keys(a);
    return keys.length === Object.keys(b).length && keys.every(key =>
        Object.prototype.hasOwnProperty.call(b, key) && equalField(Reflect.get(a, key), Reflect.get(b, key)));
}

const editableFields = ['layout', 'edges', 'schedule', 'dependencyConfig', 'parameterBinding', 'runtimeTimezone'] as const;

export function relocateFlowDocument(document: OfflineFlowDocument, path: string): OfflineFlowDocument {
    const oldDir = document.path.match(/^_flows\/(.+)\/[^/]+$/)?.[1];
    const newDir = path.match(/^_flows\/(.+)\/[^/]+$/)?.[1];
    const prefix = `scripts/${oldDir}/`;
    const transferPrefix = `transfers/${oldDir?.split('/').pop()}/`;
    const flowId = newDir?.split('/').pop() || document.flowId;
    return {
        ...document,
        path,
        flowId,
        stages: document.stages.map(stage => ({
            ...stage,
            nodes: stage.nodes.map(node => {
                if (!oldDir || !newDir || !node.scriptPath) return node;
                if (node.scriptPath.startsWith(prefix)) {
                    return { ...node, scriptPath: 'scripts/' + newDir + '/' + node.scriptPath.slice(prefix.length) };
                }
                if (node.kind === 'TRANSFER' && node.scriptPath.startsWith(transferPrefix)) {
                    return { ...node, scriptPath: 'transfers/' + flowId + '/' + node.scriptPath.slice(transferPrefix.length) };
                }
                return node;
            }),
        })),
    };
}

export function sameFlowBusinessContent(before: OfflineFlowDocument, after: OfflineFlowDocument) {
    const moved = relocateFlowDocument(before, after.path);
    return equalField(moved.stages, after.stages)
        && editableFields.every(key => equalField(before[key] ?? null, after[key] ?? null));
}

// 基线只认回包。工作稿保留最新拓扑，按 taskId 吸收发出后用户没再改过的字段。
export function rebaseFlowDraftSession(
    sent: OfflineFlowDocument,
    server: OfflineFlowDocument,
    latest: FlowDraftSession,
): FlowDraftSession {
    const workingDraft = structuredClone({ ...server, stages: latest.workingDraft.stages });
    const sentStages = sent.stages;
    const savedStages = server.stages;
    for (let i = 0; i < workingDraft.stages.length; i += 1) {
        const stage = workingDraft.stages[i];
        const sentStage = sentStages[i];
        const savedStage = savedStages[i];
        if (!sentStage || !savedStage || stage.stageId !== sentStage.stageId) continue;
        if (equalField(stage.parallel, sentStage.parallel)) {
            if (Object.prototype.hasOwnProperty.call(savedStage, 'parallel')) stage.parallel = savedStage.parallel;
            else delete (stage as { parallel?: boolean }).parallel;
        }
    }
    const sentNodes = new Map(sent.stages.flatMap(s => s.nodes).map(n => [n.taskId, n]));
    const savedNodes = new Map(server.stages.flatMap(s => s.nodes).map(n => [n.taskId, n]));
    for (const stage of workingDraft.stages) {
        for (const node of stage.nodes) {
            const previous = sentNodes.get(node.taskId);
            const saved = savedNodes.get(node.taskId);
            if (!previous || !saved) continue;
            const keepDraft = node.transferDraftValid === false || (node.transferDraft !== undefined
                && !equalField(node.transferDraft, previous.transfer));
            for (const key of new Set([...Object.keys(previous), ...Object.keys(saved)])) {
                if (keepDraft && (key === 'transferDraft' || key === 'transferDraftValid')) continue;
                if (!equalField(Reflect.get(node, key), Reflect.get(previous, key))) continue;
                if (Object.prototype.hasOwnProperty.call(saved, key)) Reflect.set(node, key, structuredClone(Reflect.get(saved, key)));
                else Reflect.deleteProperty(node, key);
            }
        }
    }
    for (const key of editableFields) {
        if (!equalField(latest.workingDraft[key], sent[key])) {
            Object.assign(workingDraft, { [key]: structuredClone(latest.workingDraft[key]) });
        }
    }
    return {
        ...latest,
        baseDocument: structuredClone(server),
        workingDraft,
        conflict: null,
    };
}

export function updateFlowScheduleDraft(
    session: FlowDraftSession,
    schedule: OfflineFlowSchedule,
): FlowDraftSession {
    return updateFlowDraftDocument(session, (draft) => {
        draft.schedule = {
            ...schedule,
            timezone: draft.runtimeTimezone ?? schedule.timezone,
        };
    });
}

export function updateFlowDependencyDraft(
    session: FlowDraftSession,
    config: OfflineFlowDependencySettings,
): FlowDraftSession {
    return updateFlowDraftDocument(session, (draft) => {
        draft.dependencyConfig = {
            ...config,
            dependencies: config.dependencies.map((ref) => ({ ...ref })),
        };
    });
}

export function updateFlowParameterBindingDraft(
    session: FlowDraftSession,
    parameterBinding: FlowParameterBinding | null,
): FlowDraftSession {
    return updateFlowDraftDocument(session, (draft) => {
        draft.parameterBinding = parameterBinding ? {
            ...parameterBinding,
            definitions: parameterBinding.definitions.map((definition) => ({ ...definition })),
            bindings: parameterBinding.bindings?.map((item) => ({
                ...item,
                definitions: item.definitions.map((d) => ({ ...d })),
            })),
        } : null;
    });
}

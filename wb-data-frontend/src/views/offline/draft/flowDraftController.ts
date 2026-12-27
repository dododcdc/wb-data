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

export function rebaseFlowDraftSession(
    session: FlowDraftSession,
    serverDocument: OfflineFlowDocument,
    options?: { latestSession?: FlowDraftSession | null },
): FlowDraftSession {
    const nextDocument = cloneDocument(serverDocument);
    const nextWorking = cloneDocument(serverDocument);
    const latest = options?.latestSession;
    if (latest && latest.path === session.path) {
        const local = latest.workingDraft;
        const sent = session.workingDraft;
        // PUT 发出后用户又改动的顶层可编辑字段保留到工作稿（基线保持服务端文档不变）
        const topFields = ['layout', 'edges', 'schedule', 'dependencyConfig', 'parameterBinding', 'runtimeTimezone'] as const;
        for (const field of topFields) {
            if (JSON.stringify(local[field]) !== JSON.stringify(sent[field])) {
                Object.assign(nextWorking, { [field]: structuredClone(local[field]) });
            }
        }
        for (const stage of nextWorking.stages) {
            for (const nextNode of stage.nodes) {
                const localNode = local.stages.flatMap((s) => s.nodes).find((n) => n.taskId === nextNode.taskId);
                const sentNode = sent.stages.flatMap((s) => s.nodes).find((n) => n.taskId === nextNode.taskId);
                if (!localNode) continue;
                // 本地未落盘的 transferDraft（未完成或与已发送 transfer 不一致）不被服务端旧 transfer 抹掉
                if (
                    localNode.transferDraft !== undefined
                    && (localNode.transferDraftValid === false
                        || JSON.stringify(localNode.transferDraft) !== JSON.stringify(sentNode?.transfer ?? null))
                ) {
                    nextNode.transferDraft = structuredClone(localNode.transferDraft);
                    nextNode.transferDraftValid = localNode.transferDraftValid;
                }
                if ((localNode.scriptContent ?? '') !== (sentNode?.scriptContent ?? '')) {
                    nextNode.scriptContent = localNode.scriptContent;
                }
                if (JSON.stringify(localNode.transfer ?? null) !== JSON.stringify(sentNode?.transfer ?? null)) {
                    nextNode.transfer = localNode.transfer ? structuredClone(localNode.transfer) : undefined;
                }
                if (localNode.dataSourceId !== sentNode?.dataSourceId) nextNode.dataSourceId = localNode.dataSourceId;
                if (localNode.dataSourceType !== sentNode?.dataSourceType) nextNode.dataSourceType = localNode.dataSourceType;
                if (JSON.stringify(localNode.hiveConf ?? null) !== JSON.stringify(sentNode?.hiveConf ?? null)) {
                    nextNode.hiveConf = localNode.hiveConf ? structuredClone(localNode.hiveConf) : undefined;
                }
            }
        }
    }
    return {
        ...session,
        baseDocument: nextDocument,
        workingDraft: nextWorking,
        selectedNodeId: session.selectedNodeId,
        selectedTaskIds: [...session.selectedTaskIds],
        conflict: null,
    };
}

/**
 * 改名自救：把本地未保存快照里的可编辑内容叠加到刚拉取的新服务端会话工作稿上。
 * 身份、命名空间、基线与脚本路径以服务端新文档为准，避免旧目录 scriptPath 被写回新任务。
 */
export function mergeLocalDraftOntoServerSession(
    session: FlowDraftSession,
    localDraftDocument: OfflineFlowDocument,
): FlowDraftSession {
    const base = cloneDocument(session.baseDocument);
    const local = cloneDocument(localDraftDocument);
    const serverScriptPathByTaskId = new Map<string, string | undefined>();
    for (const stage of base.stages) {
        for (const node of stage.nodes) {
            serverScriptPathByTaskId.set(node.taskId, node.scriptPath);
        }
    }
    const workingDraft: OfflineFlowDocument = {
        ...local,
        groupId: base.groupId,
        path: base.path,
        flowId: base.flowId,
        namespace: base.namespace,
        documentHash: base.documentHash,
        documentUpdatedAt: base.documentUpdatedAt,
        stages: local.stages.map((stage) => ({
            ...stage,
            nodes: stage.nodes.map((node) => {
                const serverScriptPath = serverScriptPathByTaskId.get(node.taskId);
                return serverScriptPath !== undefined ? { ...node, scriptPath: serverScriptPath } : { ...node };
            }),
        })),
    };
    return {
        ...session,
        baseDocument: base,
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

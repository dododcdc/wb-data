import type { Edge, Node } from '@xyflow/react';
import type { NodePosition, OfflineFlowDocument, OfflineFlowEdge } from '../../../api/offline';
import { serializeHiveConfForSignature } from '../editor/hiveConf';

function sortObjectEntries<T>(record: Record<string, T>) {
    return Object.entries(record).sort(([left], [right]) => left.localeCompare(right));
}

export function buildLayoutFromCanvasNodes(nodes: Node[]): Record<string, NodePosition> {
    const layout: Record<string, NodePosition> = {};
    for (const node of nodes) {
        layout[node.id] = {
            x: node.position.x,
            y: node.position.y,
        };
    }
    return layout;
}

export function buildEdgesFromCanvasEdges(edges: Edge[]): OfflineFlowEdge[] {
    return edges
        .map((edge) => ({
            source: edge.source,
            target: edge.target,
        }))
        .sort((left, right) => `${left.source}->${left.target}`.localeCompare(`${right.source}->${right.target}`));
}

export function buildFlowDocumentSignature(document: OfflineFlowDocument | null) {
    if (!document) return '';

    const canonicalNodes = document.stages
        .flatMap((stage) => stage.nodes)
        .map((node) => ({
            taskId: node.taskId,
            kind: node.kind,
            scriptPath: node.scriptPath,
            scriptContent: node.kind === 'TRANSFER' ? null : (node.scriptContent ?? ''),
            dataSourceId: node.dataSourceId ?? null,
            dataSourceType: node.dataSourceType ?? null,
            transfer: node.transfer ?? null,
            transferDraft: node.transferDraft ?? null,
            transferDraftValid: node.transferDraftValid ?? null,
            hiveConf: serializeHiveConfForSignature(node.hiveConf),
        }))
        .sort((left, right) => left.taskId.localeCompare(right.taskId));

    return JSON.stringify({
        runtimeTimezone: document.runtimeTimezone ?? null,
        nodes: canonicalNodes,
        edges: buildEdgesFromCanvasEdges(document.edges.map((edge) => ({
            id: `${edge.source}->${edge.target}`,
            source: edge.source,
            target: edge.target,
            position: { x: 0, y: 0 },
            data: {},
        }))),
        layout: sortObjectEntries(document.layout).map(([taskId, position]) => ({
            taskId,
            x: position.x,
            y: position.y,
        })),
        schedule: document.schedule ? {
            cron: document.schedule.cron,
            timezone: document.schedule.timezone,
            enabled: document.schedule.enabled,
            period: document.schedule.period,
            retryEnabled: Boolean(document.schedule.retryEnabled),
            retryCount: document.schedule.retryEnabled ? (document.schedule.retryCount ?? null) : null,
            retryIntervalMinutes: document.schedule.retryEnabled ? (document.schedule.retryIntervalMinutes ?? null) : null,
        } : null,
        dependencyConfig: {
            dependencies: [...(document.dependencyConfig?.dependencies ?? [])]
                .sort((left, right) => left.groupId - right.groupId || left.flowId.localeCompare(right.flowId)),
            failurePolicy: document.dependencyConfig?.failurePolicy ?? 'CONTINUE',
            crossGroupDependency: document.dependencyConfig?.crossGroupDependency ?? 'ALLOW',
        },
        parameterBinding: document.parameterBinding ? {
            parameterGroupId: document.parameterBinding.parameterGroupId ?? null,
            code: document.parameterBinding.code,
            boundVersion: document.parameterBinding.boundVersion,
            bindings: document.parameterBinding.bindings
                ? document.parameterBinding.bindings.map((binding) => ({
                    parameterGroupId: binding.parameterGroupId ?? null,
                    code: binding.code,
                    boundVersion: binding.boundVersion,
                }))
                : null,
        } : null,
    });
}

export function applyCanvasStateToDocument(
    document: OfflineFlowDocument,
    nodes: Node[],
    edges: Edge[],
): OfflineFlowDocument {
    const remainingNodeIds = new Set(nodes.map((node) => node.id));

    return {
        ...document,
        stages: document.stages
            .map((stage) => ({
                ...stage,
                nodes: stage.nodes
                    .filter((node) => remainingNodeIds.has(node.taskId))
                    .map((node) => ({ ...node })),
            }))
            .filter((stage) => stage.nodes.length > 0),
        edges: buildEdgesFromCanvasEdges(edges),
        layout: buildLayoutFromCanvasNodes(nodes),
    };
}

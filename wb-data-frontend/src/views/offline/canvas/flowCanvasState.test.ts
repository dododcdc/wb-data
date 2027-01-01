import { describe, expect, it } from 'vitest';

import type { OfflineFlowDocument } from '../../../api/offline';
import { buildFlowDocumentSignature } from './flowCanvasState';

function makeDoc(overrides: Partial<OfflineFlowDocument> = {}): OfflineFlowDocument {
    return {
        groupId: 1,
        path: '_flows/retail_dw/02_dwd/dwd_order_detail_hive/flow.yaml',
        flowId: 'dwd_order_detail_hive',
        namespace: 'pg-1',
        documentHash: 'hash-1',
        documentUpdatedAt: 100,
        stages: [
            {
                stageId: 'main',
                parallel: false,
                nodes: [
                    {
                        taskId: 'hive_sql_node_1',
                        kind: 'HIVE_SQL',
                        scriptPath: 'scripts/h.sql',
                        scriptContent: 'SELECT 1',
                        dataSourceId: 6,
                        dataSourceType: 'HIVE',
                    },
                    {
                        taskId: 'transfer_node_1',
                        kind: 'TRANSFER',
                        scriptPath: 'transfers/t.json',
                        scriptContent: '',
                    },
                ],
            },
        ],
        edges: [{ source: 'hive_sql_node_1', target: 'transfer_node_1' }],
        layout: {
            hive_sql_node_1: { x: 100, y: 100 },
            transfer_node_1: { x: 300, y: 100 },
        },
        schedule: null,
        dependencyConfig: {
            dependencies: [],
            failurePolicy: 'CONTINUE',
            crossGroupDependency: 'ALLOW',
        },
        runtimeTimezone: 'Asia/Shanghai',
        ...overrides,
    };
}

describe('buildFlowDocumentSignature', () => {
    it('ignores backend-normalized stageId, parallel flag, node ordering, and transfer scriptContent null', () => {
        const clientDraft = makeDoc();
        const serverNormalized = makeDoc({
            stages: [
                {
                    stageId: 'flow_dag',
                    parallel: true,
                    nodes: [
                        {
                            taskId: 'transfer_node_1',
                            kind: 'TRANSFER',
                            scriptPath: 'transfers/t.json',
                            scriptContent: null as unknown as string,
                        },
                        {
                            taskId: 'hive_sql_node_1',
                            kind: 'HIVE_SQL',
                            scriptPath: 'scripts/h.sql',
                            scriptContent: 'SELECT 1',
                            dataSourceId: 6,
                            dataSourceType: 'HIVE',
                        },
                    ],
                },
            ],
        });

        expect(buildFlowDocumentSignature(clientDraft)).toBe(buildFlowDocumentSignature(serverNormalized));
    });

    it('detects actual node content edits', () => {
        const before = makeDoc();
        const after = makeDoc({
            stages: [
                {
                    ...before.stages[0],
                    nodes: [
                        { ...before.stages[0].nodes[0], scriptContent: 'SELECT 2' },
                        before.stages[0].nodes[1],
                    ],
                },
            ],
        });

        expect(buildFlowDocumentSignature(before)).not.toBe(buildFlowDocumentSignature(after));
    });
});

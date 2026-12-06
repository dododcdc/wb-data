import * as fc from 'fast-check';
import { describe, expect, it } from 'vitest';

import type { OfflineFlowDocument } from '../../../api/offline';
import { buildFlowDocumentSignature } from '../canvas/flowCanvasState';
import { addFlowNode, flattenFlowDocumentNodes, renameFlowNode } from './flowDocumentMutations';
import { readRecoverySnapshot, removeRecoverySnapshot, writeRecoverySnapshot } from './recoverySnapshotStore';

function createBaseDocument(): OfflineFlowDocument {
    return {
        groupId: 1,
        path: '_flows/demo/flow.yaml',
        flowId: 'demo',
        namespace: 'pg-1',
        documentHash: 'h0',
        documentUpdatedAt: 1000,
        runtimeTimezone: 'Asia/Shanghai',
        stages: [
            {
                stageId: 'main',
                parallel: false,
                nodes: [
                    {
                        taskId: 'data_a',
                        kind: 'SHELL',
                        scriptPath: 'scripts/demo/data_a.sh',
                        scriptContent: 'echo data_a',
                    },
                    {
                        taskId: 'a',
                        kind: 'SHELL',
                        scriptPath: 'scripts/demo/a.sh',
                        scriptContent: 'echo a',
                    },
                ],
            },
        ],
        edges: [{ source: 'data_a', target: 'a' }],
        layout: {
            data_a: { x: 100, y: 100 },
            a: { x: 300, y: 100 },
        },
        parameterBinding: {
            parameterGroupId: 10,
            code: 'pg_primary',
            boundVersion: 1,
            status: 'CURRENT',
            definitions: [],
            bindings: [
                {
                    parameterGroupId: 10,
                    code: 'pg_primary',
                    boundVersion: 1,
                    status: 'CURRENT',
                    definitions: [],
                },
            ],
        },
    };
}

describe('flowDraftAndMutations properties', () => {
    it('adding N nodes at identical coordinates produces pairwise non-overlapping positions without moving existing nodes', () => {
        fc.assert(
            fc.property(fc.integer({ min: 1, max: 10 }), fc.integer({ min: 0, max: 400 }), (count, coord) => {
                let doc = createBaseDocument();
                let selected: string[] = [];
                for (let i = 0; i < count; i += 1) {
                    const beforeLayout = { ...doc.layout };
                    const res = addFlowNode({
                        document: doc,
                        kind: 'SHELL',
                        position: { x: coord, y: coord },
                        selectedTaskIds: selected,
                    });
                    expect(res.ok).toBe(true);
                    if (!res.ok) return;
                    for (const [id, pos] of Object.entries(beforeLayout)) {
                        expect(res.document.layout[id]).toEqual(pos);
                    }
                    doc = res.document;
                    selected = res.nextSelectedTaskIds;
                }

                const allNodes = flattenFlowDocumentNodes(doc);
                const coords = allNodes.map((n) => doc.layout[n.taskId]);
                for (let i = 0; i < coords.length; i += 1) {
                    for (let j = i + 1; j < coords.length; j += 1) {
                        const overlap = Math.abs(coords[i].x - coords[j].x) < 1 && Math.abs(coords[i].y - coords[j].y) < 1;
                        expect(overlap).toBe(false);
                    }
                }
            }),
            { numRuns: 50 },
        );
    });

    it('renaming node a -> b preserves other nodes scriptPath and is invertible', () => {
        fc.assert(
            fc.property(
                fc.stringMatching(/^[a-z][a-z0-9_]{1,12}$/).filter((id) => id !== 'a' && id !== 'data_a'),
                (newId) => {
                    const base = createBaseDocument();
                    const renamed = renameFlowNode({
                        document: base,
                        oldId: 'a',
                        newId,
                        activeNodeId: 'a',
                        selectedTaskIds: ['a'],
                    });
                    expect(renamed.ok).toBe(true);
                    if (!renamed.ok) return;

                    const nodes = flattenFlowDocumentNodes(renamed.document);
                    expect(nodes.find((n) => n.taskId === 'data_a')?.scriptPath).toBe('scripts/demo/data_a.sh');
                    expect(nodes.find((n) => n.taskId === newId)?.scriptPath).toBe(`scripts/demo/${newId}.sh`);

                    const reverted = renameFlowNode({
                        document: renamed.document,
                        oldId: newId,
                        newId: 'a',
                        activeNodeId: renamed.nextActiveNodeId,
                        selectedTaskIds: renamed.nextSelectedTaskIds,
                    });
                    expect(reverted.ok).toBe(true);
                    if (!reverted.ok) return;
                    expect(buildFlowDocumentSignature(reverted.document)).toBe(buildFlowDocumentSignature(base));
                },
            ),
            { numRuns: 80 },
        );
    });

    it('buildFlowDocumentSignature detects multi-group parameterBinding.bindings changes', () => {
        fc.assert(
            fc.property(fc.integer({ min: 2, max: 100 }), fc.integer({ min: 11, max: 99 }), (nextVersion, extraGroupId) => {
                const base = createBaseDocument();
                const modified: OfflineFlowDocument = {
                    ...base,
                    parameterBinding: {
                        ...base.parameterBinding!,
                        bindings: [
                            ...base.parameterBinding!.bindings!,
                            {
                                parameterGroupId: extraGroupId,
                                code: `pg_${extraGroupId}`,
                                boundVersion: nextVersion,
                                status: 'CURRENT',
                                definitions: [],
                            },
                        ],
                    },
                };
                expect(buildFlowDocumentSignature(modified)).not.toBe(buildFlowDocumentSignature(base));
            }),
            { numRuns: 50 },
        );
    });

    it('readRecoverySnapshot never throws on arbitrary corrupted JSON payloads', () => {
        fc.assert(
            fc.property(fc.string({ maxLength: 100 }), (corruptRaw) => {
                const key = 'wb-data:offline-recovery:1:main:_flows/corrupt/flow.yaml';
                globalThis.localStorage?.setItem(key, corruptRaw);
                const result = readRecoverySnapshot(1, '_flows/corrupt/flow.yaml', 'main');
                expect(result).toBeNull();
                removeRecoverySnapshot(1, '_flows/corrupt/flow.yaml', 'main');
            }),
            { numRuns: 100 },
        );

        const base = createBaseDocument();
        writeRecoverySnapshot(1, base.path, {
            document: base,
            baseDocumentHash: base.documentHash,
            baseDocumentUpdatedAt: base.documentUpdatedAt,
            selectedNodeId: 'a',
            selectedTaskIds: ['a'],
            updatedAt: 1234,
        }, 'main');
        expect(readRecoverySnapshot(1, base.path, 'main')?.selectedNodeId).toBe('a');
        removeRecoverySnapshot(1, base.path, 'main');
    });
});

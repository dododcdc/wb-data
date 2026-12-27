import { describe, expect, it } from 'vitest';
import { toLogViewerItems } from './useExecutionLogControls';

describe('toLogViewerItems', () => {
    it('maps orchestration and blank task ids to 编排层 while keeping business node ids', () => {
        const items = toLogViewerItems(
            [
                { timestamp: 't1', level: 'INFO', taskId: null, message: 'null task' },
                { timestamp: 't2', level: 'INFO', taskId: undefined, message: 'undefined task' },
                { timestamp: 't3', level: 'INFO', taskId: '', message: 'empty task' },
                { timestamp: 't4', level: 'INFO', taskId: '   ', message: 'whitespace task' },
                { timestamp: 't5', level: 'INFO', taskId: 'flow_dag', message: 'dag task' },
                { timestamp: 't6', level: 'WARN', taskId: 'parallel_1', message: 'parallel 1' },
                { timestamp: 't7', level: 'ERROR', taskId: 'parallel_stage_2', message: 'parallel stage' },
                { timestamp: 't8', level: 'INFO', taskId: 'sql_node_1', message: 'sql node' },
                { timestamp: 't9', level: 'INFO', taskId: 'transfer_node_2', message: 'transfer node' },
            ],
            new Set(),
        );

        expect(items.map((item) => item.taskId)).toEqual([
            '编排层',
            '编排层',
            '编排层',
            '编排层',
            '编排层',
            '编排层',
            '编排层',
            'sql_node_1',
            'transfer_node_2',
        ]);
    });

    it('filters by activeLevels while preserving original index', () => {
        const items = toLogViewerItems(
            [
                { timestamp: 't1', level: 'INFO', taskId: 'sql_node_1', message: 'info' },
                { timestamp: 't2', level: 'ERROR', taskId: 'parallel_1', message: 'error' },
            ],
            new Set(['ERROR']),
        );

        expect(items).toEqual([
            {
                timestamp: 't2',
                level: 'ERROR',
                taskId: '编排层',
                message: 'error',
                index: 1,
            },
        ]);
    });
});

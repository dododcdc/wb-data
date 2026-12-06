import type { OfflineFlowNodeKind } from '../../api/offline';
import { getExecutionPresentation } from '../../components/execution/executionPresentation';
import { isOfflineFlowNodeKind } from '../../components/execution/offlineNodeKinds';

export function resolveOperationsDagNodeKind(kind: string): OfflineFlowNodeKind {
    return isOfflineFlowNodeKind(kind) ? kind : 'SHELL';
}

export function resolveOperationsDagStatusTone(status: string): 'success' | 'failed' | 'running' | 'neutral' {
    const tone = getExecutionPresentation(status).dotTone;
    if (tone === 'success') return 'success';
    if (tone === 'failed') return 'failed';
    if (tone === 'running') return 'running';
    return 'neutral';
}

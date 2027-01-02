import type { OfflineFlowDocument } from '../../../api/offline';
import type { FeedbackPayload } from '../../../hooks/useOperationFeedback';
import {
    findFirstNodeWithInvalidDataSource,
    validateSqlNodeDataSourceRequirement,
} from '../editor/nodeEditorDataSourceRules';
import { sameFlowBusinessContent, type FlowDraftSession } from './flowDraftController';
import {
    buildSaveFlowDocumentRequest,
    findFirstNodeWithInvalidTransferEditorDraft,
    type PendingNodeOverrideForSave,
} from './flowSaveTransaction';
import type { RecoverySnapshot } from './recoverySnapshotStore';

/**
 * 计算 PUT 持久化载荷签名（忽略服务端版本哈希与更新时间），
 * 用于判定当前脏草稿是否因配置未填完整而与上一次成功保存载荷等价。
 */
export function computePutPayloadSignature(
    groupId: number,
    session: Pick<FlowDraftSession, 'path' | 'workingDraft' | 'baseDocument'>,
): string | null {
    try {
        return JSON.stringify(
            buildSaveFlowDocumentRequest(groupId, session),
            (key, value: unknown) => (key === 'documentHash' || key === 'documentUpdatedAt' ? undefined : value),
        );
    } catch {
        return null;
    }
}

export function buildMovedAwayKey(groupId: number, branch: string, path: string): string {
    return JSON.stringify([groupId, branch, path]);
}

/**
 * 重命名后打开目标任务时决定本地恢复快照是否可直接免确认续接：
 * 仅当重命名前后业务内容一致时，把基线哈希平滑更新到新文档，避免误报冲突。
 */
export function rebaseRenameRecoverySnapshot(
    rename: { base: OfflineFlowDocument; candidate: RecoverySnapshot | null },
    payload: OfflineFlowDocument,
): RecoverySnapshot | null {
    const { candidate, base } = rename;
    if (candidate && sameFlowBusinessContent(base, payload)) {
        return {
            ...candidate,
            requiresConfirmation: false,
            baseDocumentHash: payload.documentHash,
            baseDocumentUpdatedAt: payload.documentUpdatedAt,
        };
    }
    return candidate;
}

/**
 * 校验文档是否满足提交/执行前的配置完整性（Transfer 节点配置 + SQL 数据源绑定），
 * 返回 null 表示校验通过，否则返回可直接呈现给用户的反馈载荷。
 */
export function validateFlowDocumentForAction(
    document: OfflineFlowDocument | null,
    nodeOverride?: PendingNodeOverrideForSave,
): FeedbackPayload | null {
    if (!document) return null;

    const invalidTransferDraftNode = findFirstNodeWithInvalidTransferEditorDraft(document, nodeOverride);
    if (invalidTransferDraftNode) {
        return {
            tone: 'error',
            title: 'Transfer 配置未完成',
            detail: `请完善节点「${invalidTransferDraftNode.taskId}」的配置`,
        };
    }

    const invalidNode = findFirstNodeWithInvalidDataSource(document, nodeOverride);
    if (invalidNode) {
        const validation = validateSqlNodeDataSourceRequirement({
            kind: invalidNode.kind,
            dataSourceId: invalidNode.dataSourceId,
            dataSourceType: invalidNode.dataSourceType,
            strict: true,
            taskId: invalidNode.taskId,
        });
        if (!validation.allowed && validation.feedback) {
            return validation.feedback;
        }
    }
    return null;
}

export function buildFlowCommitRequestOptions(
    branch: string,
    includePendingDeletions?: boolean,
): { includePendingDeletions?: boolean; branch?: string } | undefined {
    const commitOptions: { includePendingDeletions?: boolean; branch?: string } = {};
    if (includePendingDeletions !== undefined) {
        commitOptions.includePendingDeletions = includePendingDeletions;
    }
    if (branch) {
        commitOptions.branch = branch;
    }
    return Object.keys(commitOptions).length > 0 ? commitOptions : undefined;
}

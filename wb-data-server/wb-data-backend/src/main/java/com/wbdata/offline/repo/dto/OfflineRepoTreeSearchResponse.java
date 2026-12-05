package com.wbdata.offline.repo.dto;

/**
 * 服务端目录树搜索响应，返回仅包含匹配节点及其祖先链的稀疏目录树。
 */
public record OfflineRepoTreeSearchResponse(
        Long groupId,
        OfflineRepoTreeNodeResponse root,
        int matchCount,
        boolean truncated
) {
}

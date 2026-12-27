package com.wbdata.offline.repo.dto;

import java.util.List;
import java.util.Map;

/**
 * 懒加载目录子节点响应，按需返回单级目录子节点与 locate-in-tree 所需的祖先链节点。
 */
public record OfflineRepoTreeChildrenResponse(
        Long groupId,
        String rootName,
        String parentPath,
        List<OfflineRepoTreeNodeResponse> children,
        Map<String, List<OfflineRepoTreeNodeResponse>> childrenByParent,
        List<OfflineRepoTreeNodeResponse> recentFlowNodes
) {
    public OfflineRepoTreeChildrenResponse {
        children = children == null ? List.of() : List.copyOf(children);
        childrenByParent = childrenByParent == null ? Map.of() : Map.copyOf(childrenByParent);
        recentFlowNodes = recentFlowNodes == null ? List.of() : List.copyOf(recentFlowNodes);
    }
}

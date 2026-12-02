package com.wbdata.query.dto;

import com.wbdata.plugin.api.ColumnMetadata;

import java.util.List;
import java.util.Map;

/**
 * 分页查询结果响应，保持与 {@link com.wbdata.plugin.api.QueryResult} 字段兼容，
 * 并附带交互式结果分页信息与服务端结果会话 ID。
 */
public record QueryPageResponse(
        String resultId,
        List<ColumnMetadata> columns,
        List<Map<String, Object>> rows,
        long executionTimeMs,
        String message,
        boolean truncated,
        int rowLimit,
        int page,
        int pageSize,
        int totalRows,
        int totalPages,
        boolean hasNextPage,
        boolean hasPreviousPage
) {
}

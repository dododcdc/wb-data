package com.wbdata.query.dto;

import com.wbdata.query.entity.WbQueryHistory;

import java.time.LocalDateTime;

public record QueryHistoryItemResponse(
        Long id,
        Long dataSourceId,
        String dataSourceName,
        String dataSourceType,
        String databaseName,
        String sql,
        String status,
        long executionTimeMs,
        Integer rowCount,
        String errorMessage,
        LocalDateTime executedAt
) {
    public static QueryHistoryItemResponse from(WbQueryHistory entity) {
        return new QueryHistoryItemResponse(
                entity.getId(),
                entity.getDatasourceId(),
                entity.getDatasourceName(),
                entity.getDatasourceType(),
                entity.getDatabaseName(),
                entity.getSqlText(),
                entity.getStatus(),
                entity.getExecutionTimeMs() != null ? entity.getExecutionTimeMs() : 0L,
                entity.getRowCount(),
                entity.getErrorMessage(),
                entity.getExecutedAt()
        );
    }
}

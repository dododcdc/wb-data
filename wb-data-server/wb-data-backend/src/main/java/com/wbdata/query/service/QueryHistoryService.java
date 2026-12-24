package com.wbdata.query.service;

import com.wbdata.common.dto.PageResult;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.query.dto.QueryHistoryItemResponse;

public interface QueryHistoryService {

    String STATUS_SUCCESS = "SUCCESS";
    String STATUS_FAILED = "FAILED";

    void recordSuccess(Long groupId,
                       Long userId,
                       DataSource dataSource,
                       String database,
                       String sql,
                       long executionTimeMs,
                       Integer rowCount);

    void recordFailure(Long groupId,
                       Long userId,
                       DataSource dataSource,
                       String database,
                       String sql,
                       long executionTimeMs,
                       String errorMessage);

    PageResult<QueryHistoryItemResponse> listHistory(Long groupId,
                                                     Long userId,
                                                     Long dataSourceId,
                                                     String status,
                                                     String keyword,
                                                     int page,
                                                     int size);

    void deleteHistory(Long groupId, Long userId, Long historyId);

    int clearHistory(Long groupId, Long userId);

    int cleanupExpiredHistory();
}

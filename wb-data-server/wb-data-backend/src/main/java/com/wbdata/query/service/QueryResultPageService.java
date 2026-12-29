package com.wbdata.query.service;

import com.wbdata.query.dto.QueryPageResponse;

public interface QueryResultPageService {

    /**
     * 执行查询并返回指定分页，同时在需要时缓存结果会话以供后续翻页。
     */
    default QueryPageResponse executePagedQuery(Long dataSourceId, String sql, String database, Integer page, Integer pageSize) {
        return executePagedQuery(dataSourceId, sql, database, page, pageSize, false);
    }

    /**
     * 执行查询并返回指定分页，支持显式携带高危 SQL 二次确认标记。
     */
    default QueryPageResponse executePagedQuery(Long dataSourceId,
                                                String sql,
                                                String database,
                                                Integer page,
                                                Integer pageSize,
                                                boolean confirmHighRisk) {
        return executePagedQuery(dataSourceId, sql, database, page, pageSize, confirmHighRisk, null);
    }

    /**
     * 执行查询并返回指定分页，支持高危 SQL 确认标记与客户端查询标识（用于慢 SQL 主动取消）。
     */
    QueryPageResponse executePagedQuery(Long dataSourceId,
                                        String sql,
                                        String database,
                                        Integer page,
                                        Integer pageSize,
                                        boolean confirmHighRisk,
                                        String queryId);

    /**
     * 根据服务端缓存的结果会话 ID 获取指定页数据。
     */
    QueryPageResponse getPage(String resultId, Integer page, Integer pageSize);
}

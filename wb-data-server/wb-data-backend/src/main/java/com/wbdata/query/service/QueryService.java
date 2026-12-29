package com.wbdata.query.service;

import com.wbdata.plugin.api.QueryExecutionListener;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.plugin.api.QueryRowHandler;
import com.wbdata.plugin.api.QueryStreamSummary;

public interface QueryService {
    default QueryResult executeQuery(Long dataSourceId, String sql, String database) {
        return executeQuery(dataSourceId, sql, database, null, false);
    }

    default QueryResult executeQuery(Long dataSourceId, String sql, String database, Integer rowLimit) {
        return executeQuery(dataSourceId, sql, database, rowLimit, false);
    }

    QueryResult executeQuery(Long dataSourceId, String sql, String database, Integer rowLimit, boolean confirmHighRisk);

    default QueryResult executeQuery(Long dataSourceId,
                                     String sql,
                                     String database,
                                     Integer rowLimit,
                                     boolean confirmHighRisk,
                                     QueryExecutionListener executionListener) {
        return executeQuery(dataSourceId, sql, database, rowLimit, confirmHighRisk);
    }

    QueryStreamSummary streamQuery(Long dataSourceId, String sql, String database, Integer rowLimit,
                                   QueryRowHandler rowHandler);
}

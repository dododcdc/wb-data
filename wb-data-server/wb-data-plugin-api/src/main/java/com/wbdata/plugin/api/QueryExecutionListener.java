package com.wbdata.plugin.api;

import java.sql.Statement;

/**
 * 可选的查询语句生命周期监听器，用于支持交互式慢 SQL 主动取消（{@link Statement#cancel()}）。
 */
public interface QueryExecutionListener {

    void onStatementCreated(Statement statement);

    default void onStatementClosed(Statement statement) {
    }
}

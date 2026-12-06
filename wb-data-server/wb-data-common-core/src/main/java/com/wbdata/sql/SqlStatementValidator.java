package com.wbdata.sql;

// 词法边界按 PostgreSQL standard_conforming_strings=on、MySQL 默认转义规则处理，委托 QuerySqlInspector 单一实现。
public final class SqlStatementValidator {

    private SqlStatementValidator() {
    }

    public static boolean isSingleStatement(String sql, String dataSourceType) {
        boolean supported = "MYSQL".equalsIgnoreCase(dataSourceType)
                || "POSTGRESQL".equalsIgnoreCase(dataSourceType)
                || "CLICKHOUSE".equalsIgnoreCase(dataSourceType);
        return supported && sql != null && QuerySqlInspector.inspect(sql, dataSourceType).singleStatement();
    }
}

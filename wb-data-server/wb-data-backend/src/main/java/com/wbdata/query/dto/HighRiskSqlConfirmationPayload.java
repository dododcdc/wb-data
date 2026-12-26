package com.wbdata.query.dto;

import com.wbdata.sql.QuerySqlInspector;

/**
 * 后端识别到高危 SQL 且请求未携带二次确认标记时，随 HTTP 409 返回的结构化提示载荷。
 */
public record HighRiskSqlConfirmationPayload(
        String code,
        String kind,
        String label,
        String summary,
        String dataSourceName,
        String databaseName
) {
    public static final String ERROR_CODE = "HIGH_RISK_SQL_CONFIRMATION_REQUIRED";

    public static HighRiskSqlConfirmationPayload of(QuerySqlInspector.HighRiskKind kind,
                                                    String dataSourceName,
                                                    String databaseName) {
        return new HighRiskSqlConfirmationPayload(
                ERROR_CODE,
                kind.name(),
                kind.label(),
                kind.summary(),
                dataSourceName,
                databaseName
        );
    }
}

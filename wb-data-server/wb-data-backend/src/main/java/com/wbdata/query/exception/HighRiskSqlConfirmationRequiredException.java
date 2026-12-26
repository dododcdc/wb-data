package com.wbdata.query.exception;

import com.wbdata.query.dto.HighRiskSqlConfirmationPayload;
import com.wbdata.sql.QuerySqlInspector;

/**
 * 自助查询命中高危 SQL（DROP / TRUNCATE / 无 WHERE 的 DELETE 或 UPDATE）且未携带二次确认标记时抛出。
 */
public class HighRiskSqlConfirmationRequiredException extends RuntimeException {

    private final QuerySqlInspector.HighRiskKind kind;
    private final String dataSourceName;
    private final String databaseName;

    public HighRiskSqlConfirmationRequiredException(QuerySqlInspector.HighRiskKind kind,
                                                    String dataSourceName,
                                                    String databaseName) {
        super("检测到高危 SQL（" + kind.label() + "），请在确认影响范围后点击确认执行。");
        this.kind = kind;
        this.dataSourceName = dataSourceName;
        this.databaseName = databaseName;
    }

    public QuerySqlInspector.HighRiskKind getKind() {
        return kind;
    }

    public String getDataSourceName() {
        return dataSourceName;
    }

    public String getDatabaseName() {
        return databaseName;
    }

    public HighRiskSqlConfirmationPayload toPayload() {
        return HighRiskSqlConfirmationPayload.of(kind, dataSourceName, databaseName);
    }
}

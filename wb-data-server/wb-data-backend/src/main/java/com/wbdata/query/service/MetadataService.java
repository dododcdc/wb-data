package com.wbdata.query.service;

import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.TableSummary;
import java.util.List;

public interface MetadataService {
    List<String> getDatabases(Long dataSourceId);

    PageResult<TableSummary> getTables(Long dataSourceId, String databaseName, String keyword, int page, int size);

    List<ColumnMetadata> getColumns(Long dataSourceId, String databaseName, String tableName);

    default String getTableDdl(Long dataSourceId, String databaseName, String tableName) {
        return "";
    }

    com.wbdata.plugin.api.DialectMetadata getDialectMetadata(Long dataSourceId);

    com.wbdata.plugin.api.DialectMetadata getDialectMetadataByType(String dataSourceType);

    default void invalidate(Long dataSourceId) {
    }
}

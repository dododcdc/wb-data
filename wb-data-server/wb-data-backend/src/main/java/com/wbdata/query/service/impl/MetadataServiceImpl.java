package com.wbdata.query.service.impl;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.TableSummary;
import com.wbdata.query.service.MetadataService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class MetadataServiceImpl implements MetadataService {

    private final DataSourceService dataSourceService;
    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;

    @Override
    public List<String> getDatabases(Long dataSourceId) {
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return Collections.emptyList();
        }

        return pluginRegistry.getPlugin(ds.getType())
                .map(plugin -> plugin.getDatabases(connectionInfoFactory.pooled(ds)))
                .orElse(Collections.emptyList());
    }

    @Override
    public PageResult<TableSummary> getTables(Long dataSourceId, String databaseName, String keyword, int page, int size) {
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return new PageResult<>(Collections.emptyList(), 0, page, size);
        }

        return pluginRegistry.getPlugin(ds.getType())
                .map(plugin -> plugin.getTables(connectionInfoFactory.pooled(ds), databaseName, keyword, page, size))
                .orElse(new PageResult<>(Collections.emptyList(), 0, page, size));
    }

    @Override
    public List<ColumnMetadata> getColumns(Long dataSourceId, String databaseName, String tableName) {
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return Collections.emptyList();
        }

        return pluginRegistry.getPlugin(ds.getType())
                .map(plugin -> plugin.getColumns(connectionInfoFactory.pooled(ds), databaseName, tableName))
                .orElse(Collections.emptyList());
    }

    @Override
    public DialectMetadata getDialectMetadata(Long dataSourceId) {
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return new DialectMetadata(null, null, null);
        }

        return getDialectMetadataByType(ds.getType());
    }

    @Override
    public DialectMetadata getDialectMetadataByType(String dataSourceType) {
        String normalizedType = normalizePluginType(dataSourceType);
        if (normalizedType == null) {
            return new DialectMetadata(null, null, null);
        }

        return pluginRegistry.getPlugin(normalizedType)
                .map(DataSourcePlugin::getDialectMetadata)
                .orElseGet(() -> new DialectMetadata(null, null, null));
    }

    private static String normalizePluginType(String dataSourceType) {
        if (dataSourceType == null || dataSourceType.isBlank()) {
            return null;
        }
        String normalized = dataSourceType.trim().toUpperCase(Locale.ROOT);
        if ("HIVE_SQL".equals(normalized)) {
            return "HIVE";
        }
        return normalized;
    }
}

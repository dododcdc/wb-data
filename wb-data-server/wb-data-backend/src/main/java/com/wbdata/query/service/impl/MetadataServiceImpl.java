package com.wbdata.query.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.event.DataSourceInvalidatedEvent;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.TableSummary;
import com.wbdata.query.service.MetadataService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class MetadataServiceImpl implements MetadataService {

    private static final int DATABASES_CACHE_MAX_SIZE = 200;
    private static final int TABLES_CACHE_MAX_SIZE = 1000;
    private static final int COLUMNS_CACHE_MAX_SIZE = 5000;
    private static final int DDL_CACHE_MAX_SIZE = 2000;
    private static final long DATABASES_AND_TABLES_TTL_MINUTES = 2;
    private static final long COLUMNS_TTL_MINUTES = 5;

    private final DataSourceService dataSourceService;
    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;

    private final Cache<Long, List<String>> databasesCache = Caffeine.newBuilder()
            .maximumSize(DATABASES_CACHE_MAX_SIZE)
            .expireAfterWrite(DATABASES_AND_TABLES_TTL_MINUTES, TimeUnit.MINUTES)
            .build();

    private final Cache<TablesCacheKey, PageResult<TableSummary>> tablesCache = Caffeine.newBuilder()
            .maximumSize(TABLES_CACHE_MAX_SIZE)
            .expireAfterWrite(DATABASES_AND_TABLES_TTL_MINUTES, TimeUnit.MINUTES)
            .build();

    private final Cache<ColumnsCacheKey, List<ColumnMetadata>> columnsCache = Caffeine.newBuilder()
            .maximumSize(COLUMNS_CACHE_MAX_SIZE)
            .expireAfterWrite(COLUMNS_TTL_MINUTES, TimeUnit.MINUTES)
            .build();

    private final Cache<ColumnsCacheKey, String> ddlCache = Caffeine.newBuilder()
            .maximumSize(DDL_CACHE_MAX_SIZE)
            .expireAfterWrite(COLUMNS_TTL_MINUTES, TimeUnit.MINUTES)
            .build();

    private record TablesCacheKey(Long dataSourceId, String databaseKey, String keywordKey, int page, int size) {
    }

    private record ColumnsCacheKey(Long dataSourceId, String databaseKey, String tableKey) {
    }

    @Override
    public List<String> getDatabases(Long dataSourceId) {
        if (dataSourceId == null) {
            return Collections.emptyList();
        }
        List<String> cached = databasesCache.getIfPresent(dataSourceId);
        if (cached != null) {
            return cached;
        }

        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return Collections.emptyList();
        }
        Optional<DataSourcePlugin> plugin = pluginRegistry.getPlugin(ds.getType());
        if (plugin.isEmpty()) {
            return Collections.emptyList();
        }

        List<String> loaded = List.copyOf(plugin.get().getDatabases(connectionInfoFactory.pooled(ds)));
        databasesCache.put(dataSourceId, loaded);
        return loaded;
    }

    @Override
    public PageResult<TableSummary> getTables(Long dataSourceId, String databaseName, String keyword, int page, int size) {
        if (dataSourceId == null) {
            return new PageResult<>(Collections.emptyList(), 0, page, size);
        }
        TablesCacheKey key = new TablesCacheKey(
                dataSourceId,
                normalizeCacheKey(databaseName),
                normalizeCacheKey(keyword),
                page,
                size
        );
        PageResult<TableSummary> cached = tablesCache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }

        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return new PageResult<>(Collections.emptyList(), 0, page, size);
        }
        Optional<DataSourcePlugin> plugin = pluginRegistry.getPlugin(ds.getType());
        if (plugin.isEmpty()) {
            return new PageResult<>(Collections.emptyList(), 0, page, size);
        }

        PageResult<TableSummary> loaded = plugin.get().getTables(connectionInfoFactory.pooled(ds), databaseName, keyword, page, size);
        PageResult<TableSummary> immutableResult = new PageResult<>(
                loaded.data() == null ? List.of() : List.copyOf(loaded.data()),
                loaded.total(),
                loaded.page(),
                loaded.size()
        );
        tablesCache.put(key, immutableResult);
        return immutableResult;
    }

    @Override
    public List<ColumnMetadata> getColumns(Long dataSourceId, String databaseName, String tableName) {
        if (dataSourceId == null) {
            return Collections.emptyList();
        }
        ColumnsCacheKey key = new ColumnsCacheKey(
                dataSourceId,
                normalizeCacheKey(databaseName),
                normalizeCacheKey(tableName)
        );
        List<ColumnMetadata> cached = columnsCache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }

        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return Collections.emptyList();
        }
        Optional<DataSourcePlugin> plugin = pluginRegistry.getPlugin(ds.getType());
        if (plugin.isEmpty()) {
            return Collections.emptyList();
        }

        List<ColumnMetadata> loaded = List.copyOf(plugin.get().getColumns(connectionInfoFactory.pooled(ds), databaseName, tableName));
        columnsCache.put(key, loaded);
        return loaded;
    }

    @Override
    public String getTableDdl(Long dataSourceId, String databaseName, String tableName) {
        if (dataSourceId == null) {
            return "";
        }
        ColumnsCacheKey key = new ColumnsCacheKey(
                dataSourceId,
                normalizeCacheKey(databaseName),
                normalizeCacheKey(tableName)
        );
        String cached = ddlCache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }

        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return "";
        }
        Optional<DataSourcePlugin> plugin = pluginRegistry.getPlugin(ds.getType());
        if (plugin.isEmpty()) {
            return "";
        }

        String ddl = plugin.get().getTableDdl(connectionInfoFactory.pooled(ds), databaseName, tableName);
        if (ddl != null && !ddl.isBlank()) {
            ddlCache.put(key, ddl);
            return ddl;
        }
        return "";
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

    @EventListener
    public void onDataSourceInvalidated(DataSourceInvalidatedEvent event) {
        if (event != null) {
            invalidate(event.dataSourceId());
        }
    }

    @Override
    public void invalidate(Long dataSourceId) {
        if (dataSourceId == null) {
            return;
        }
        databasesCache.invalidate(dataSourceId);
        List<TablesCacheKey> tableKeys = tablesCache.asMap().keySet().stream()
                .filter(k -> Objects.equals(k.dataSourceId(), dataSourceId))
                .toList();
        tablesCache.invalidateAll(tableKeys);
        List<ColumnsCacheKey> columnKeys = columnsCache.asMap().keySet().stream()
                .filter(k -> Objects.equals(k.dataSourceId(), dataSourceId))
                .toList();
        columnsCache.invalidateAll(columnKeys);
        List<ColumnsCacheKey> ddlKeys = ddlCache.asMap().keySet().stream()
                .filter(k -> Objects.equals(k.dataSourceId(), dataSourceId))
                .toList();
        ddlCache.invalidateAll(ddlKeys);
    }

    private static String normalizeCacheKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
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

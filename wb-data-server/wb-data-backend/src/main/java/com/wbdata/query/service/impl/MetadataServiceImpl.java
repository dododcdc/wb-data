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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
public class MetadataServiceImpl implements MetadataService {

    private static final int DATABASES_CACHE_MAX_SIZE = 200;
    private static final int TABLES_CACHE_MAX_SIZE = 500;
    private static final int COLUMNS_CACHE_MAX_SIZE = 5000;
    private static final int DDL_CACHE_MAX_SIZE = 2000;
    private static final long DATABASES_AND_TABLES_TTL_MINUTES = 2;
    private static final long COLUMNS_TTL_MINUTES = 5;

    private final DataSourceService dataSourceService;
    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;
    private final ConcurrentHashMap<Long, AtomicLong> cacheGenerations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> dataSourceTypes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<LockKey, Object> loadingLocks = new ConcurrentHashMap<>();

    private final Cache<Long, List<String>> databasesCache = Caffeine.newBuilder()
            .maximumSize(DATABASES_CACHE_MAX_SIZE)
            .expireAfterWrite(DATABASES_AND_TABLES_TTL_MINUTES, TimeUnit.MINUTES)
            .build();

    private final Cache<TablesCacheKey, List<TableSummary>> tablesCache = Caffeine.newBuilder()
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

    private record LockKey(String namespace, Object key) {
    }

    private record TablesCacheKey(Long dataSourceId, String databaseKey) {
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

        return loadWithStampedeAndInvalidationGuard(
                databasesCache,
                "db",
                dataSourceId,
                dataSourceId,
                () -> List.copyOf(plugin.get().getDatabases(connectionInfoFactory.pooled(ds))),
                loaded -> true);
    }

    @Override
    public PageResult<TableSummary> getTables(Long dataSourceId, String databaseName, String keyword, int page, int size) {
        if (dataSourceId == null) {
            return new PageResult<>(Collections.emptyList(), 0, Math.max(page, 1), size > 0 ? Math.min(size, 1000) : 200);
        }

        String cachedType = dataSourceTypes.get(dataSourceId);
        if (cachedType != null) {
            TablesCacheKey fastKey = new TablesCacheKey(
                    dataSourceId,
                    normalizeCacheKey(databaseName, isCaseSensitiveEngine(cachedType))
            );
            List<TableSummary> cached = tablesCache.getIfPresent(fastKey);
            if (cached != null) {
                return filterAndPaginateTables(cached, keyword, page, size);
            }
        }

        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return new PageResult<>(Collections.emptyList(), 0, Math.max(page, 1), size > 0 ? Math.min(size, 1000) : 200);
        }
        Optional<DataSourcePlugin> plugin = pluginRegistry.getPlugin(ds.getType());
        if (plugin.isEmpty()) {
            return new PageResult<>(Collections.emptyList(), 0, Math.max(page, 1), size > 0 ? Math.min(size, 1000) : 200);
        }

        boolean caseSensitive = isCaseSensitiveEngine(ds.getType());
        TablesCacheKey key = new TablesCacheKey(
                dataSourceId,
                normalizeCacheKey(databaseName, caseSensitive)
        );
        List<TableSummary> allTables = loadWithStampedeAndInvalidationGuard(
                tablesCache,
                "tbl",
                key,
                dataSourceId,
                ds.getType(),
                () -> {
                    List<TableSummary> loaded = plugin.get().listAllTables(
                            connectionInfoFactory.pooled(ds), databaseName);
                    return loaded == null ? List.of() : List.copyOf(loaded);
                },
                loaded -> true);
        return filterAndPaginateTables(allTables, keyword, page, size);
    }

    @Override
    public List<ColumnMetadata> getColumns(Long dataSourceId, String databaseName, String tableName) {
        if (dataSourceId == null) {
            return Collections.emptyList();
        }
        String cachedType = dataSourceTypes.get(dataSourceId);
        if (cachedType != null) {
            boolean caseSensitive = isCaseSensitiveEngine(cachedType);
            ColumnsCacheKey fastKey = new ColumnsCacheKey(
                    dataSourceId,
                    normalizeCacheKey(databaseName, caseSensitive),
                    normalizeCacheKey(tableName, caseSensitive)
            );
            List<ColumnMetadata> cached = columnsCache.getIfPresent(fastKey);
            if (cached != null) {
                return cached;
            }
        }
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return Collections.emptyList();
        }
        Optional<DataSourcePlugin> plugin = pluginRegistry.getPlugin(ds.getType());
        if (plugin.isEmpty()) {
            return Collections.emptyList();
        }

        boolean caseSensitive = isCaseSensitiveEngine(ds.getType());
        ColumnsCacheKey key = new ColumnsCacheKey(
                dataSourceId,
                normalizeCacheKey(databaseName, caseSensitive),
                normalizeCacheKey(tableName, caseSensitive)
        );
        return loadWithStampedeAndInvalidationGuard(
                columnsCache,
                "col",
                key,
                dataSourceId,
                ds.getType(),
                () -> List.copyOf(plugin.get().getColumns(connectionInfoFactory.pooled(ds), databaseName, tableName)),
                loaded -> !loaded.isEmpty());
    }

    @Override
    public String getTableDdl(Long dataSourceId, String databaseName, String tableName) {
        if (dataSourceId == null) {
            return "";
        }
        String cachedType = dataSourceTypes.get(dataSourceId);
        if (cachedType != null) {
            boolean caseSensitive = isCaseSensitiveEngine(cachedType);
            ColumnsCacheKey fastKey = new ColumnsCacheKey(
                    dataSourceId,
                    normalizeCacheKey(databaseName, caseSensitive),
                    normalizeCacheKey(tableName, caseSensitive)
            );
            String cached = ddlCache.getIfPresent(fastKey);
            if (cached != null) {
                return cached;
            }
        }
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            return "";
        }
        Optional<DataSourcePlugin> plugin = pluginRegistry.getPlugin(ds.getType());
        if (plugin.isEmpty()) {
            return "";
        }

        boolean caseSensitive = isCaseSensitiveEngine(ds.getType());
        ColumnsCacheKey key = new ColumnsCacheKey(
                dataSourceId,
                normalizeCacheKey(databaseName, caseSensitive),
                normalizeCacheKey(tableName, caseSensitive)
        );
        String ddl = loadWithStampedeAndInvalidationGuard(
                ddlCache,
                "ddl",
                key,
                dataSourceId,
                ds.getType(),
                () -> {
                    String raw = plugin.get().getTableDdl(connectionInfoFactory.pooled(ds), databaseName, tableName);
                    return raw != null && !raw.isBlank() ? raw : "";
                },
                loaded -> loaded != null && !loaded.isBlank());
        return ddl == null ? "" : ddl;
    }

    private <K, V> V loadWithStampedeAndInvalidationGuard(
            Cache<K, V> cache,
            String namespace,
            K key,
            Long dataSourceId,
            Supplier<V> loader,
            Predicate<V> shouldCache) {
        return loadWithStampedeAndInvalidationGuard(cache, namespace, key, dataSourceId, null, loader, shouldCache);
    }

    private <K, V> V loadWithStampedeAndInvalidationGuard(
            Cache<K, V> cache,
            String namespace,
            K key,
            Long dataSourceId,
            String dataSourceType,
            Supplier<V> loader,
            Predicate<V> shouldCache) {
        V cached = cache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        LockKey lockKey = new LockKey(namespace, key);
        Object lock = loadingLocks.computeIfAbsent(lockKey, ignored -> new Object());
        synchronized (lock) {
            try {
                cached = cache.getIfPresent(key);
                if (cached != null) {
                    return cached;
                }
                long genBefore = currentGeneration(dataSourceId);
                V loaded = loader.get();
                if (shouldCache.test(loaded) && currentGeneration(dataSourceId) == genBefore) {
                    cache.put(key, loaded);
                    if (dataSourceType != null) {
                        dataSourceTypes.put(dataSourceId, dataSourceType);
                    }
                }
                return loaded;
            } finally {
                loadingLocks.remove(lockKey, lock);
            }
        }
    }

    private long currentGeneration(Long dataSourceId) {
        AtomicLong gen = cacheGenerations.get(dataSourceId);
        return gen != null ? gen.get() : 0L;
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
        cacheGenerations.computeIfAbsent(dataSourceId, ignored -> new AtomicLong(0L)).incrementAndGet();
        dataSourceTypes.remove(dataSourceId);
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

    private static PageResult<TableSummary> filterAndPaginateTables(
            List<TableSummary> allTables, String keyword, int page, int size) {
        int safePage = Math.max(page, 1);
        int safeSize = size > 0 ? Math.min(size, 1000) : 200;
        if (allTables == null || allTables.isEmpty()) {
            return new PageResult<>(Collections.emptyList(), 0, safePage, safeSize);
        }
        String normalizedKeyword = keyword == null ? null : keyword.trim().toLowerCase(Locale.ROOT);
        List<TableSummary> matched;
        if (normalizedKeyword == null || normalizedKeyword.isEmpty()) {
            matched = allTables;
        } else {
            matched = allTables.stream()
                    .filter(table -> table != null && table.name() != null
                            && table.name().toLowerCase(Locale.ROOT).contains(normalizedKeyword))
                    .toList();
        }
        int total = matched.size();
        long offset = (long) (safePage - 1) * safeSize;
        int fromIndex = (int) Math.min(offset, total);
        int toIndex = (int) Math.min((long) fromIndex + safeSize, total);
        return new PageResult<>(List.copyOf(matched.subList(fromIndex, toIndex)), total, safePage, safeSize);
    }

    private static boolean isCaseSensitiveEngine(String dataSourceType) {
        if (dataSourceType == null) {
            return false;
        }
        String normalized = dataSourceType.trim().toUpperCase(Locale.ROOT);
        return "POSTGRESQL".equals(normalized) || "CLICKHOUSE".equals(normalized);
    }

    private static String normalizeCacheKey(String value, boolean caseSensitive) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return caseSensitive ? trimmed : trimmed.toLowerCase(Locale.ROOT);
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

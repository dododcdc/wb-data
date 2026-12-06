package com.wbdata.query.service.impl;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.QueryRequest;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.plugin.api.QueryRowHandler;
import com.wbdata.plugin.api.QueryStreamSummary;
import com.wbdata.query.service.MetadataService;
import com.wbdata.query.service.QueryService;
import com.wbdata.sql.QuerySqlInspector;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class QueryServiceImpl implements QueryService {

    private final DataSourceService dataSourceService;
    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;
    private final MetadataService metadataService;

    @Autowired
    public QueryServiceImpl(DataSourceService dataSourceService,
                            DataSourcePluginRegistry pluginRegistry,
                            DataSourceConnectionInfoFactory connectionInfoFactory,
                            MetadataService metadataService) {
        this.dataSourceService = dataSourceService;
        this.pluginRegistry = pluginRegistry;
        this.connectionInfoFactory = connectionInfoFactory;
        this.metadataService = metadataService;
    }

    QueryServiceImpl(DataSourceService dataSourceService,
                     DataSourcePluginRegistry pluginRegistry,
                     DataSourceConnectionInfoFactory connectionInfoFactory) {
        this(dataSourceService, pluginRegistry, connectionInfoFactory, null);
    }

    @Override
    public QueryResult executeQuery(Long dataSourceId, String sql, String database) {
        return executeQuery(dataSourceId, sql, database, null);
    }

    @Override
    public QueryResult executeQuery(Long dataSourceId, String sql, String database, Integer rowLimit) {
        PluginTarget target = resolvePluginTarget(dataSourceId);
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(sql, target.dataSource().getType());
        if (!inspection.singleStatement()) {
            throw new IllegalArgumentException("自助查询仅支持单条 SQL 语句执行，请选中单条语句后再执行");
        }
        DataSourceConnectionInfo connectionInfo = inspection.sessionMutating()
                ? connectionInfoFactory.bypassingPool(target.dataSource(), database)
                : connectionInfoFactory.pooled(target.dataSource(), database);
        QueryResult result = target.plugin().executeQuery(new QueryRequest(connectionInfo, inspection.executableSql(), rowLimit, null));
        if (inspection.ddlStatement() && metadataService != null) {
            metadataService.invalidate(dataSourceId);
        }
        return result;
    }

    @Override
    public QueryStreamSummary streamQuery(Long dataSourceId, String sql, String database, Integer rowLimit,
                                          QueryRowHandler rowHandler) {
        PluginTarget target = resolvePluginTarget(dataSourceId);
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(sql, target.dataSource().getType());
        if (!inspection.readOnlyQuery()) {
            throw new IllegalArgumentException("异步导出仅支持只读查询语句（如 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN）");
        }
        return target.plugin().streamQuery(
                new QueryRequest(connectionInfoFactory.pooled(target.dataSource(), database), inspection.executableSql(), rowLimit, null),
                rowHandler);
    }

    private PluginTarget resolvePluginTarget(Long dataSourceId) {
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null) {
            throw new IllegalArgumentException("数据源不存在: " + dataSourceId);
        }
        if ("DISABLED".equalsIgnoreCase(ds.getStatus())) {
            throw new IllegalArgumentException("数据源已禁用，无法执行查询");
        }
        DataSourcePlugin plugin = pluginRegistry.getPlugin(ds.getType())
                .orElseThrow(() -> new IllegalArgumentException("未找到对应类型的插件: " + ds.getType()));
        return new PluginTarget(ds, plugin);
    }

    private record PluginTarget(DataSource dataSource, DataSourcePlugin plugin) {
    }
}

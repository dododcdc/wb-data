package com.wbdata.offline.transfer.service;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.offline.transfer.dto.TransferTableMetadataResponse;
import com.wbdata.offline.transfer.dto.TransferWriteModeOption;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.TableDetail;
import com.wbdata.plugin.api.TableSummary;
import com.wbdata.query.service.MetadataService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

@Service
public class TransferMetadataService {

    private static final Set<String> SUPPORTED_TYPES = Set.of("MYSQL", "POSTGRESQL", "CLICKHOUSE", "HIVE");
    private static final List<TransferWriteModeOption> NON_PARTITIONED_WRITE_MODES = List.of(
            new TransferWriteModeOption("append", "Append"),
            new TransferWriteModeOption("overwrite_table", "Overwrite table"));
    private static final List<TransferWriteModeOption> HIVE_PARTITIONED_WRITE_MODES = List.of(
            new TransferWriteModeOption("append", "Append"),
            new TransferWriteModeOption("overwrite_partition", "Overwrite partition"));

    private final DataSourceService dataSourceService;
    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;
    @Nullable
    private final MetadataService metadataService;

    public TransferMetadataService(DataSourceService dataSourceService,
                                   DataSourcePluginRegistry pluginRegistry,
                                   DataSourceConnectionInfoFactory connectionInfoFactory) {
        this(dataSourceService, pluginRegistry, connectionInfoFactory, null);
    }

    @Autowired
    public TransferMetadataService(DataSourceService dataSourceService,
                                   DataSourcePluginRegistry pluginRegistry,
                                   DataSourceConnectionInfoFactory connectionInfoFactory,
                                   @Autowired(required = false) @Nullable MetadataService metadataService) {
        this.dataSourceService = dataSourceService;
        this.pluginRegistry = pluginRegistry;
        this.connectionInfoFactory = connectionInfoFactory;
        this.metadataService = metadataService;
    }

    public List<String> getDatabases(Long dataSourceId) {
        DataSource dataSource = requireSupportedDataSource(dataSourceId);
        if (metadataService != null) {
            return metadataService.getDatabases(dataSourceId);
        }
        return pluginRegistry.getPlugin(dataSource.getType())
                .map(plugin -> plugin.getDatabases(connectionInfoFactory.pooled(dataSource)))
                .orElseThrow(() -> unsupportedType(dataSource.getType()));
    }

    public PageResult<TableSummary> getTables(Long dataSourceId, String databaseName, String keyword, int page, int size) {
        DataSource dataSource = requireSupportedDataSource(dataSourceId);
        return pluginRegistry.getPlugin(dataSource.getType())
                .map(plugin -> plugin.getTables(connectionInfoFactory.pooled(dataSource), databaseName, keyword, page, size))
                .orElseThrow(() -> unsupportedType(dataSource.getType()));
    }

    public TransferTableMetadataResponse getTableMetadata(Long dataSourceId, String databaseName, String tableName) {
        DataSource dataSource = requireSupportedDataSource(dataSourceId);
        TableDetail detail = getTableDetail(dataSource, databaseName, tableName);
        List<TransferWriteModeOption> writeModes = "HIVE".equals(dataSource.getType()) && detail.partitioned()
                ? HIVE_PARTITIONED_WRITE_MODES
                : NON_PARTITIONED_WRITE_MODES;
        return new TransferTableMetadataResponse(
                detail.columns(),
                detail.partitionColumns(),
                detail.partitioned(),
                writeModes);
    }

    public DataSource requireSupportedDataSource(Long dataSourceId) {
        DataSource dataSource = dataSourceService.getById(dataSourceId);
        if (dataSource == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "数据源不存在");
        }
        if ("DISABLED".equalsIgnoreCase(dataSource.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据源已禁用");
        }
        if (!SUPPORTED_TYPES.contains(dataSource.getType())) {
            throw unsupportedType(dataSource.getType());
        }
        return dataSource;
    }

    private ResponseStatusException unsupportedType(String type) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "暂不支持的数据源类型: " + type);
    }

    public TableDetail getTableDetail(DataSource dataSource, String databaseName, String tableName) {
        return pluginRegistry.getPlugin(dataSource.getType())
                .map(plugin -> plugin.getTableDetail(connectionInfoFactory.pooled(dataSource), databaseName, tableName))
                .orElseThrow(() -> unsupportedType(dataSource.getType()));
    }
}

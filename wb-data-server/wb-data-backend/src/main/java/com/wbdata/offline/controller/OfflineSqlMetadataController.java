package com.wbdata.offline.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.DialectMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.TableSummary;
import com.wbdata.query.service.MetadataService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Tag(name = "离线开发", description = "离线 SQL 编辑器元数据与方言提示")
@RestController
@RequestMapping("/api/v1/groups/{groupId}/offline/sql")
@RequiredArgsConstructor
public class OfflineSqlMetadataController {

    private final MetadataService metadataService;
    private final AuthorizedDataSourceService authorizedDataSourceService;

    @Operation(summary = "获取离线 SQL 数据源数据库列表")
    @GetMapping("/datasources/{dataSourceId}/databases")
    public Result<List<String>> getDatabases(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable Long groupId,
            @PathVariable Long dataSourceId) {
        requireEnabledDataSourceInGroup(dataSourceId, groupId);
        return Result.success(metadataService.getDatabases(dataSourceId));
    }

    @Operation(summary = "获取离线 SQL 数据源表列表")
    @GetMapping("/datasources/{dataSourceId}/tables")
    public Result<PageResult<TableSummary>> getTables(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable Long groupId,
            @PathVariable Long dataSourceId,
            @RequestParam String databaseName,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "200") int size) {
        requireEnabledDataSourceInGroup(dataSourceId, groupId);
        return Result.success(metadataService.getTables(dataSourceId, databaseName, keyword, page, size));
    }

    @Operation(summary = "获取离线 SQL 数据源表字段列表")
    @GetMapping("/datasources/{dataSourceId}/columns")
    public Result<List<ColumnMetadata>> getColumns(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable Long groupId,
            @PathVariable Long dataSourceId,
            @RequestParam String databaseName,
            @RequestParam String tableName) {
        requireEnabledDataSourceInGroup(dataSourceId, groupId);
        return Result.success(metadataService.getColumns(dataSourceId, databaseName, tableName));
    }

    @Operation(summary = "获取离线 SQL 数据源建表语句")
    @GetMapping("/datasources/{dataSourceId}/ddl")
    public Result<String> getTableDdl(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable Long groupId,
            @PathVariable Long dataSourceId,
            @RequestParam String databaseName,
            @RequestParam String tableName) {
        requireEnabledDataSourceInGroup(dataSourceId, groupId);
        return Result.success(metadataService.getTableDdl(dataSourceId, databaseName, tableName));
    }

    @Operation(summary = "获取离线 SQL 数据源方言特性")
    @GetMapping("/datasources/{dataSourceId}/dialect")
    public Result<DialectMetadata> getDialectMetadata(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable Long groupId,
            @PathVariable Long dataSourceId) {
        requireEnabledDataSourceInGroup(dataSourceId, groupId);
        return Result.success(metadataService.getDialectMetadata(dataSourceId));
    }

    @Operation(summary = "按数据源类型获取方言特性")
    @GetMapping("/dialects/{dataSourceType}")
    public Result<DialectMetadata> getDialectMetadataByType(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @PathVariable Long groupId,
            @PathVariable String dataSourceType) {
        return Result.success(metadataService.getDialectMetadataByType(dataSourceType));
    }

    private void requireEnabledDataSourceInGroup(Long dataSourceId, Long groupId) {
        DataSource dataSource = authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.DATASOURCE_READ);
        if (!groupId.equals(dataSource.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "数据源不存在");
        }
    }
}

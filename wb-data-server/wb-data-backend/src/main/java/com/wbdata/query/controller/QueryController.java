package com.wbdata.query.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.datasource.service.AuthorizedDataSourceService;
import com.wbdata.common.Result;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.PageResult;
import com.wbdata.plugin.api.TableSummary;
import com.wbdata.query.dto.HighRiskSqlConfirmationPayload;
import com.wbdata.query.dto.QueryCancelResponse;
import com.wbdata.query.dto.QueryExportCreateRequest;
import com.wbdata.query.dto.QueryExportTaskResponse;
import com.wbdata.query.dto.QueryHistoryItemResponse;
import com.wbdata.query.dto.QueryPageResponse;
import com.wbdata.query.enums.ExportFormat;
import com.wbdata.query.exception.HighRiskSqlConfirmationRequiredException;
import com.wbdata.query.exception.QueryCancelledException;
import com.wbdata.query.exception.QueryReadOnlyBlockedException;
import com.wbdata.query.service.ActiveQueryRegistry;
import com.wbdata.query.service.MetadataService;
import com.wbdata.query.service.QueryExportService;
import com.wbdata.query.service.QueryHistoryService;
import com.wbdata.query.service.QueryResultPageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 自助查询控制器
 * 提供 SQL 查询与元数据获取的 REST API 接口
 */
@Tag(name = "自助查询", description = "SQL查询与元数据获取")
@RestController
@RequestMapping("/api/v1/query")
@RequiredArgsConstructor
public class QueryController {

    private final MetadataService metadataService;
    private final QueryResultPageService queryResultPageService;
    private final QueryExportService queryExportService;
    private final QueryHistoryService queryHistoryService;
    private final AuthorizedDataSourceService authorizedDataSourceService;
    private final ActiveQueryRegistry activeQueryRegistry;

    /**
     * 获取数据源下的所有数据库列表
     */
    @Operation(summary = "获取数据源下的所有数据库")
    @GetMapping("/metadata/{dataSourceId}/databases")
    public Result<List<String>> getDatabases(@PathVariable Long dataSourceId) {
        authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        return Result.success(metadataService.getDatabases(dataSourceId));
    }

    @Operation(summary = "分页获取数据库下的表列表")
    @GetMapping("/metadata/{dataSourceId}/{databaseName}/tables")
    public Result<PageResult<TableSummary>> getTables(@PathVariable Long dataSourceId,
                                                       @PathVariable String databaseName,
                                                       @RequestParam(required = false) String keyword,
                                                       @RequestParam(defaultValue = "1") int page,
                                                       @RequestParam(defaultValue = "200") int size) {
        authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 1000);
        return Result.success(metadataService.getTables(dataSourceId, databaseName, keyword, safePage, safeSize));
    }

    @Operation(summary = "获取指定表的字段信息")
    @GetMapping("/metadata/{dataSourceId}/{databaseName}/tables/{tableName}/columns")
    public Result<List<ColumnMetadata>> getColumns(@PathVariable Long dataSourceId,
                                                    @PathVariable String databaseName,
                                                    @PathVariable String tableName) {
        authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        return Result.success(metadataService.getColumns(dataSourceId, databaseName, tableName));
    }

    @Operation(summary = "获取指定表的建表语句")
    @GetMapping("/metadata/{dataSourceId}/{databaseName}/tables/{tableName}/ddl")
    public Result<String> getTableDdl(@PathVariable Long dataSourceId,
                                      @PathVariable String databaseName,
                                      @PathVariable String tableName) {
        authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        return Result.success(metadataService.getTableDdl(dataSourceId, databaseName, tableName));
    }

    /**
     * 执行 SQL 查询并返回分页结果
     */
    @Operation(summary = "执行SQL查询")
    @PostMapping("/execute/{dataSourceId}")
    public Result<QueryPageResponse> execute(@PathVariable Long dataSourceId,
                                             @Valid @RequestBody QueryRequest request) {
        authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        return Result.success(queryResultPageService.executePagedQuery(
                dataSourceId,
                request.sql(),
                request.database(),
                request.page(),
                request.pageSize(),
                Boolean.TRUE.equals(request.confirmHighRisk()),
                request.queryId()));
    }

    @Operation(summary = "主动取消正在执行的交互式 SQL 查询")
    @PostMapping("/cancel/{queryId}")
    public Result<QueryCancelResponse> cancel(@PathVariable String queryId) {
        AuthSession session = AuthContext.require();
        return Result.success(activeQueryRegistry.cancel(queryId, session.id(), session.isSystemAdmin()));
    }

    @ExceptionHandler(QueryCancelledException.class)
    public ResponseEntity<Result<Map<String, String>>> handleQueryCancelled(QueryCancelledException ex) {
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(Result.error(
                        HttpStatus.CONFLICT.value(),
                        ex.getMessage(),
                        Map.of("code", QueryCancelledException.ERROR_CODE, "queryId", ex.getQueryId())));
    }

    @ExceptionHandler(HighRiskSqlConfirmationRequiredException.class)
    public ResponseEntity<Result<HighRiskSqlConfirmationPayload>> handleHighRiskConfirmation(
            HighRiskSqlConfirmationRequiredException ex) {
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(Result.error(HttpStatus.CONFLICT.value(), ex.getMessage(), ex.toPayload()));
    }

    @ExceptionHandler(QueryReadOnlyBlockedException.class)
    public ResponseEntity<Result<Map<String, String>>> handleQueryReadOnlyBlocked(
            QueryReadOnlyBlockedException ex) {
        return ResponseEntity
                .status(HttpStatus.FORBIDDEN)
                .body(Result.error(
                        HttpStatus.FORBIDDEN.value(),
                        ex.getMessage(),
                        Map.of("code", QueryReadOnlyBlockedException.ERROR_CODE)));
    }

    /**
     * 从服务端会话缓存分页获取查询结果
     */
    @Operation(summary = "分页获取查询结果")
    @GetMapping("/results/{resultId}")
    public Result<QueryPageResponse> getResultPage(@PathVariable String resultId,
                                                   @RequestParam(defaultValue = "1") int page,
                                                   @RequestParam(defaultValue = "100") int pageSize) {
        return Result.success(queryResultPageService.getPage(resultId, page, pageSize));
    }

    @Operation(summary = "创建异步导出任务")
    @PostMapping("/export/{dataSourceId}/tasks")
    public Result<QueryExportTaskResponse> createExportTask(@PathVariable Long dataSourceId,
                                                             @Valid @RequestBody QueryExportCreateRequest request) {
        ExportFormat format = request.format() != null ? request.format() : ExportFormat.CSV;
        return Result.success(queryExportService.createExportTask(dataSourceId, request.sql(), request.database(), format.getValue()));
    }

    @Operation(summary = "获取导出任务列表")
    @GetMapping("/export/tasks")
    public Result<List<QueryExportTaskResponse>> listExportTasks() {
        return Result.success(queryExportService.listTasks());
    }

    @Operation(summary = "获取导出任务详情")
    @GetMapping("/export/tasks/{taskId}")
    public Result<QueryExportTaskResponse> getExportTask(@PathVariable String taskId) {
        return Result.success(queryExportService.getTask(taskId));
    }

    @Operation(summary = "取消导出任务")
    @PostMapping("/export/tasks/{taskId}/cancel")
    public Result<QueryExportTaskResponse> cancelExportTask(@PathVariable String taskId) {
        return Result.success(queryExportService.cancelTask(taskId));
    }

    @Operation(summary = "下载导出文件")
    @GetMapping("/export/tasks/{taskId}/download")
    public ResponseEntity<Resource> downloadExportTask(@PathVariable String taskId) {
        QueryExportService.ExportDownload download = queryExportService.getDownload(taskId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(download.fileName()).build().toString())
                .contentType(MediaTypeFactory.getMediaType(download.fileName()).orElse(MediaType.APPLICATION_OCTET_STREAM))
                .body(download.resource());
    }

    @Operation(summary = "分页获取当前用户在项目组内的自助查询历史")
    @GetMapping("/history")
    public Result<com.wbdata.common.dto.PageResult<QueryHistoryItemResponse>> listHistory(
            @RequireGroupAuth(Permission.QUERY_USE) GroupAuthContext auth,
            @RequestParam(required = false) Long dataSourceId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "30") int size) {
        return Result.success(queryHistoryService.listHistory(
                auth.groupId(), auth.user().id(), dataSourceId, status, keyword, page, size));
    }

    @Operation(summary = "删除单条自助查询历史")
    @DeleteMapping("/history/{historyId}")
    public Result<Void> deleteHistory(
            @RequireGroupAuth(Permission.QUERY_USE) GroupAuthContext auth,
            @PathVariable Long historyId) {
        queryHistoryService.deleteHistory(auth.groupId(), auth.user().id(), historyId);
        return Result.success(null);
    }

    @Operation(summary = "清空当前用户在项目组内的自助查询历史")
    @DeleteMapping("/history")
    public Result<Integer> clearHistory(
            @RequireGroupAuth(Permission.QUERY_USE) GroupAuthContext auth) {
        return Result.success(queryHistoryService.clearHistory(auth.groupId(), auth.user().id()));
    }

    /**
     * 获取数据源的 SQL 智能提示语言特性
     */
    @Operation(summary = "获取数据源的SQL智能提示语言特性")
    @GetMapping("/metadata/{dataSourceId}/dialect")
    public Result<com.wbdata.plugin.api.DialectMetadata> getDialectMetadata(@PathVariable Long dataSourceId) {
        authorizedDataSourceService.requireEnabledDataSource(dataSourceId, Permission.QUERY_USE);
        return Result.success(metadataService.getDialectMetadata(dataSourceId));
    }
}

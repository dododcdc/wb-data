package com.wbdata.catalog.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.catalog.dto.CatalogTableDetailResponse;
import com.wbdata.catalog.dto.CatalogTableListResponse;
import com.wbdata.catalog.service.DataCatalogService;
import com.wbdata.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "数据资产与血缘目录")
@RestController
@RequestMapping("/api/v1/groups/{groupId}/catalog")
public class CatalogController {

    private final DataCatalogService catalogService;

    public CatalogController(DataCatalogService catalogService) {
        this.catalogService = catalogService;
    }

    @Operation(summary = "分页检索当前项目组的表级数据资产与血缘概览")
    @GetMapping("/tables")
    public Result<CatalogTableListResponse> listTables(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long dataSourceId,
            @RequestParam(required = false) String qualityStatus,
            @RequestParam(defaultValue = "false") boolean refresh,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return Result.success(catalogService.listTables(
                context.groupId(), branch, keyword, dataSourceId, qualityStatus, refresh, page, pageSize));
    }

    @Operation(summary = "查询指定数据表的血缘图、关联任务、表结构 DDL 与最近质量记录")
    @GetMapping("/tables/detail")
    public Result<CatalogTableDetailResponse> getTableDetail(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String branch,
            @RequestParam Long dataSourceId,
            @RequestParam(required = false) String database,
            @RequestParam String table) {
        return Result.success(catalogService.getTableDetail(
                context.groupId(), branch, dataSourceId, database, table));
    }
}

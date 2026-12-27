package com.wbdata.catalog.dto;

import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.quality.dto.QualityCheckRunResponse;

import java.util.List;

public record CatalogTableDetailResponse(
        CatalogTableSummary summary,
        String branch,
        List<CatalogFlowRef> producers,
        List<CatalogFlowRef> consumers,
        List<CatalogFlowRef> qualityTasks,
        List<CatalogLineageNode> lineageNodes,
        List<CatalogLineageEdge> lineageEdges,
        List<ColumnMetadata> columns,
        String ddl,
        String metadataError,
        List<QualityCheckRunResponse> recentQualityLogs
) {
}

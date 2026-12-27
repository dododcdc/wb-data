package com.wbdata.catalog.dto;

import java.time.LocalDateTime;
import java.util.List;

public record CatalogTableListResponse(
        String branch,
        LocalDateTime scannedAt,
        int scannedFlowCount,
        long allTableCount,
        long totalTables,
        long producedTables,
        long consumedTables,
        long qualityCoveredTables,
        long alertTables,
        int page,
        int pageSize,
        List<CatalogTableSummary> records
) {
}

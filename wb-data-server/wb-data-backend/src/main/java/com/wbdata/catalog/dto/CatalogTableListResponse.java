package com.wbdata.catalog.dto;

import java.time.LocalDateTime;
import java.util.List;

public record CatalogTableListResponse(
        String branch,
        List<String> availableBranches,
        List<BranchAssetCount> otherBranchesWithAssets,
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
    public record BranchAssetCount(String branch, int flowCount) {
    }
}

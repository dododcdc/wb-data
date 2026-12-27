package com.wbdata.catalog.dto;

public record CatalogLineageNode(
        String tableKey,
        Long dataSourceId,
        String dataSourceName,
        String dataSourceType,
        String database,
        String table,
        String layer,
        int depth,
        boolean center,
        String latestQualityStatus,
        int producerCount,
        int consumerCount
) {
}

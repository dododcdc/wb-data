package com.wbdata.catalog.dto;

import java.time.LocalDateTime;

public record CatalogTableSummary(
        String tableKey,
        Long dataSourceId,
        String dataSourceName,
        String dataSourceType,
        String database,
        String table,
        String layer,
        int producerCount,
        int consumerCount,
        int qualityRuleTaskCount,
        int upstreamTableCount,
        int downstreamTableCount,
        String latestQualityStatus,
        LocalDateTime latestQualityAt,
        String latestQualityExecutionId,
        String ownerName
) {
}

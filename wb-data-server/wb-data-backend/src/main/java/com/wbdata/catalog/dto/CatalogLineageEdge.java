package com.wbdata.catalog.dto;

import java.util.List;

public record CatalogLineageEdge(
        String sourceKey,
        String targetKey,
        List<String> flowIds,
        String edgeKind
) {
}

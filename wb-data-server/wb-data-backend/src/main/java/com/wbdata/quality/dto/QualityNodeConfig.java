package com.wbdata.quality.dto;

import java.util.List;

public record QualityNodeConfig(
        Integer version,
        String database,
        String table,
        String whereClause,
        Integer timeoutSeconds,
        List<Long> alertChannelIds,
        List<QualityRuleConfig> rules
) {
}

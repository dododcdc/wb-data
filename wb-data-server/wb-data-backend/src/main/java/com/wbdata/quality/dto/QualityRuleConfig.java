package com.wbdata.quality.dto;

import java.math.BigDecimal;
import java.util.List;

public record QualityRuleConfig(
        String id,
        String name,
        String type,
        List<String> columns,
        String customSql,
        String operator,
        BigDecimal expectedValue,
        BigDecimal expectedMin,
        BigDecimal expectedMax,
        String severity,
        Boolean enabled
) {
    public boolean isEnabled() {
        return enabled == null || enabled;
    }
}

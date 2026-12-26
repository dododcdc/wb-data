package com.wbdata.quality.dto;

import java.math.BigDecimal;

public record QualityRuleResult(
        String ruleId,
        String ruleName,
        String ruleType,
        String severity,
        String status,
        BigDecimal actualValue,
        String expectedText,
        String executedSql,
        long durationMs,
        String errorMessage
) {
}

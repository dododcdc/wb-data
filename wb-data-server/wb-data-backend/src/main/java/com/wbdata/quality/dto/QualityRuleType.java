package com.wbdata.quality.dto;

import java.util.Locale;

public enum QualityRuleType {
    ROW_COUNT,
    UNIQUE_CHECK,
    NULL_COUNT,
    NULL_RATE,
    VALUE_RANGE,
    CUSTOM_SQL;

    public static QualityRuleType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return QualityRuleType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

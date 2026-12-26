package com.wbdata.quality.dto;

import java.util.Locale;

public enum QualitySeverity {
    BLOCK,
    WARN;

    public static QualitySeverity parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return BLOCK;
        }
        try {
            return QualitySeverity.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

package com.wbdata.quality.dto;

import java.util.Locale;

public enum QualityOperator {
    EQ("="),
    NE("!="),
    GT(">"),
    GTE(">="),
    LT("<"),
    LTE("<="),
    BETWEEN("介于");

    private final String symbol;

    QualityOperator(String symbol) {
        this.symbol = symbol;
    }

    public String symbol() {
        return symbol;
    }

    public static QualityOperator parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return QualityOperator.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

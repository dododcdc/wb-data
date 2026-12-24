package com.wbdata.alert.enums;

import java.util.Locale;

public enum AlertScopeType {
    SELECTED_FLOWS,
    ALL_FLOWS;

    public static AlertScopeType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AlertScopeType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

package com.wbdata.alert.enums;

import java.util.Locale;

public enum AlertEventType {
    FAILED,
    GATE_FAILED,
    TIMEOUT,
    RECOVERY,
    KILLED,
    TEST;

    public static AlertEventType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AlertEventType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public boolean isProblemEvent() {
        return this == FAILED || this == GATE_FAILED || this == TIMEOUT;
    }
}

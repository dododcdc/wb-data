package com.wbdata.alert.enums;

import java.util.Locale;

public enum AlertEventType {
    FAILED,
    GATE_FAILED,
    TIMEOUT,
    SLA_BREACH,
    GIT_SYNC_FAILED,
    QUALITY_WARN,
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
        return this == FAILED || this == GATE_FAILED || this == TIMEOUT || this == SLA_BREACH;
    }

    public boolean supportsCooldown() {
        return this == FAILED || this == GATE_FAILED || this == TIMEOUT || this == KILLED || this == GIT_SYNC_FAILED;
    }
}

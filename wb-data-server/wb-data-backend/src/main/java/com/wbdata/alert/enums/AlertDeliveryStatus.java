package com.wbdata.alert.enums;

import java.util.Locale;

public enum AlertDeliveryStatus {
    PENDING,
    SUCCESS,
    FAILED;

    public static AlertDeliveryStatus parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AlertDeliveryStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

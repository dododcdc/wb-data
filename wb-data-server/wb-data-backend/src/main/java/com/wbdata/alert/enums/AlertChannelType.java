package com.wbdata.alert.enums;

import java.util.Locale;

public enum AlertChannelType {
    FEISHU,
    WECOM,
    DINGTALK,
    WEBHOOK;

    public static AlertChannelType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AlertChannelType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

package com.wbdata.plugin.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JDBC 连接参数白名单校验与规范化工具，供插件层与离线/传输 URL 解析复用。
 */
public final class JdbcParamValidator {

    public static final Pattern VALUE_PATTERN = Pattern.compile("^[A-Za-z0-9_./:+\\-,%]+$");

    public static final Set<String> POSTGRESQL_ALLOWED_KEYS = Set.of(
            "ssl",
            "sslmode",
            "channelbinding",
            "currentschema",
            "connecttimeout",
            "sockettimeout",
            "logintimeout",
            "tcpkeepalive",
            "applicationname",
            "preparethreshold",
            "rewritebatchedinserts",
            "stringtype"
    );

    private JdbcParamValidator() {
    }

    public static String validateAndNormalize(String rawParams, Set<String> allowedKeysLowerCase) {
        if (rawParams == null || rawParams.isBlank()) {
            return null;
        }
        String trimmed = rawParams.trim();
        if (trimmed.startsWith("?")
                || trimmed.indexOf('#') >= 0
                || trimmed.indexOf(';') >= 0
                || trimmed.indexOf('\0') >= 0
                || trimmed.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("JDBC 连接参数包含非法字符");
        }
        String[] parts = trimmed.split("&", -1);
        List<String> normalizedParts = new ArrayList<>(parts.length);
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0 || eq >= part.length() - 1) {
                throw new IllegalArgumentException("JDBC 连接参数格式应为 key=value: " + part);
            }
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (!allowedKeysLowerCase.contains(key.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("不允许的 JDBC 连接参数: " + key);
            }
            if (!VALUE_PATTERN.matcher(value).matches()) {
                throw new IllegalArgumentException("JDBC 连接参数值包含非法字符: " + key);
            }
            normalizedParts.add(key + "=" + value);
        }
        return String.join("&", normalizedParts);
    }
}

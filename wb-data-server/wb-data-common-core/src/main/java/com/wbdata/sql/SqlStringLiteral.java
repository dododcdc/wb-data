package com.wbdata.sql;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

// Plain safe literals (no quotes, backslashes, dollar signs, or control chars) render as standard
// quoted strings across supported dialects: avoids MySQL utf8mb4 collation mismatch, enables Hive
// static PARTITION (dt = '...') constants, and preserves ClickHouse/PostgreSQL literal typing.
// Values with quotes, backslashes, dollar signs (which Hive could expand via ${...}), or control
// chars fall back to hex expressions.
public final class SqlStringLiteral {

    private SqlStringLiteral() {
    }

    public static String render(String databaseType, String value) {
        if (databaseType == null || value == null) {
            throw new IllegalArgumentException("数据库类型和字符串值不能为 null");
        }
        if (isPlainSafeLiteral(value)) {
            return switch (databaseType) {
                case "MYSQL", "POSTGRESQL", "CLICKHOUSE", "HIVE" -> "'" + value + "'";
                default -> throw new IllegalArgumentException("不支持的数据库类型: " + databaseType);
            };
        }
        String hex = HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8));
        return switch (databaseType) {
            case "MYSQL" -> "CONVERT(X'" + hex + "' USING utf8mb4)";
            case "POSTGRESQL" -> "convert_from(decode('" + hex + "', 'hex'), 'UTF8')";
            case "CLICKHOUSE" -> "unhex('" + hex + "')";
            case "HIVE" -> "decode(unhex('" + hex + "'), 'UTF-8')";
            default -> throw new IllegalArgumentException("不支持的数据库类型: " + databaseType);
        };
    }

    private static boolean isPlainSafeLiteral(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\'' || c == '\\' || c == '$') {
                return false;
            }
        }
        return true;
    }
}

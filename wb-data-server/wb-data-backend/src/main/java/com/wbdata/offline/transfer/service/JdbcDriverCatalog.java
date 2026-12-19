package com.wbdata.offline.transfer.service;

import com.wbdata.datasource.entity.DataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class JdbcDriverCatalog {

    private static final Pattern HOSTNAME_OR_IPV4_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Pattern BRACKETED_IPV6_PATTERN = Pattern.compile("^\\[[0-9A-Fa-f:.]+\\]$");
    private static final Pattern DATABASE_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_.$-]+$");
    // Keep aligned with AbstractJdbcDataSourcePlugin.JDBC_PARAM_VALUE_PATTERN.
    private static final Pattern JDBC_PARAM_VALUE_PATTERN = Pattern.compile("^[A-Za-z0-9_./:+\\-,%]+$");
    private static final Set<String> ALLOWED_POSTGRESQL_JDBC_PARAMS = Set.of(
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

    private final String containerHostRewrite;

    public JdbcDriverCatalog(String containerHostRewrite) {
        this.containerHostRewrite = containerHostRewrite == null ? "" : containerHostRewrite.trim();
    }

    public JdbcConnection resolve(DataSource dataSource, String databaseName) {
        if (dataSource == null) {
            throw new IllegalArgumentException("Data source is required");
        }
        String type = normalize(dataSource.getType());
        String database = "";
        if (databaseName != null && !databaseName.isBlank()) {
            String trimmedDb = databaseName.trim();
            if (!DATABASE_NAME_PATTERN.matcher(trimmedDb).matches()) {
                throw new IllegalArgumentException("Database name contains invalid characters: " + databaseName);
            }
            database = "/" + trimmedDb;
        }
        String prefix = switch (type) {
            case "MYSQL" -> "jdbc:mysql://";
            case "POSTGRESQL" -> "jdbc:postgresql://";
            case "CLICKHOUSE" -> "jdbc:clickhouse://";
            case "HIVE" -> "jdbc:hive2://";
            default -> throw new IllegalArgumentException("Unsupported data source type: " + dataSource.getType());
        };
        String driver = switch (type) {
            case "MYSQL" -> "com.mysql.cj.jdbc.Driver";
            case "POSTGRESQL" -> "org.postgresql.Driver";
            case "CLICKHOUSE" -> "com.clickhouse.jdbc.ClickHouseDriver";
            case "HIVE" -> "org.apache.hive.jdbc.HiveDriver";
            default -> throw new IllegalArgumentException("Unsupported data source type: " + dataSource.getType());
        };
        if (dataSource.getHost() == null || dataSource.getHost().isBlank() || dataSource.getPort() == null) {
            throw new IllegalArgumentException("Data source host and port are required");
        }
        Integer port = dataSource.getPort();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Data source port must be between 1 and 65535");
        }
        String host = rewriteContainerHost(dataSource.getHost().trim(), containerHostRewrite);
        if (!isValidHost(host)) {
            throw new IllegalArgumentException("Data source host contains invalid characters: " + host);
        }
        String urlHost = "::1".equals(host) ? "[::1]" : host;
        String suffix = "POSTGRESQL".equals(type) ? resolvePostgreSqlJdbcParams(dataSource.getConnectionParams()) : "";
        return new JdbcConnection(prefix + urlHost + ":" + port + database + suffix, driver);
    }

    private static String resolvePostgreSqlJdbcParams(Map<String, Object> connectionParams) {
        if (connectionParams == null) {
            return "";
        }
        Object rawValue = connectionParams.get("jdbcParams");
        if (rawValue == null) {
            return "";
        }
        String trimmed = String.valueOf(rawValue).trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith("?")
                || trimmed.indexOf('#') >= 0
                || trimmed.indexOf(';') >= 0
                || trimmed.indexOf('\0') >= 0
                || trimmed.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("JDBC 连接参数包含非法字符");
        }
        String[] parts = trimmed.split("&", -1);
        List<String> normalized = new ArrayList<>(parts.length);
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0 || eq >= part.length() - 1) {
                throw new IllegalArgumentException("JDBC 连接参数格式应为 key=value: " + part);
            }
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (!ALLOWED_POSTGRESQL_JDBC_PARAMS.contains(key.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("不允许的 JDBC 连接参数: " + key);
            }
            if (!JDBC_PARAM_VALUE_PATTERN.matcher(value).matches()) {
                throw new IllegalArgumentException("JDBC 连接参数值包含非法字符: " + key);
            }
            normalized.add(key + "=" + value);
        }
        return "?" + String.join("&", normalized);
    }

    static boolean isValidHost(String host) {
        return HOSTNAME_OR_IPV4_PATTERN.matcher(host).matches()
                || BRACKETED_IPV6_PATTERN.matcher(host).matches()
                || "::1".equals(host);
    }

    public static String rewriteContainerHost(String host, String containerHostRewrite) {
        if (host == null || containerHostRewrite == null || containerHostRewrite.isBlank()) {
            return host;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if ("localhost".equals(normalized) || "127.0.0.1".equals(normalized) || "::1".equals(normalized)) {
            return containerHostRewrite.trim();
        }
        return host;
    }

    private String normalize(String type) {
        return type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
    }

    public record JdbcConnection(String url, String driver) {
    }
}

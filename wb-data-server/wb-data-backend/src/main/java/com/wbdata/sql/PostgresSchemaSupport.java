package com.wbdata.sql;

import org.springframework.lang.Nullable;

import java.util.Map;

/**
 * Shared PostgreSQL schema resolution and qualified table-name splitting utilities.
 */
public final class PostgresSchemaSupport {

    public static final String DEFAULT_SCHEMA = "public";

    private PostgresSchemaSupport() {
    }

    public record SchemaTable(String schema, String table) {
        public String qualified() {
            return schema + "." + table;
        }
    }

    public static String resolveDefaultSchema(@Nullable Map<String, Object> connectionParams) {
        Object raw = connectionParams == null ? null : connectionParams.get("jdbcParams");
        if (raw instanceof String jdbcParams && !jdbcParams.isBlank()) {
            for (String part : jdbcParams.split("&")) {
                int eq = part.indexOf('=');
                if (eq > 0 && "currentschema".equalsIgnoreCase(part.substring(0, eq).trim())) {
                    for (String candidate : part.substring(eq + 1).trim().split(",")) {
                        String schema = candidate.trim();
                        if (!schema.isEmpty()) {
                            return schema;
                        }
                    }
                }
            }
        }
        return DEFAULT_SCHEMA;
    }

    /**
     * Splits a PostgreSQL table reference into (schema, table), supporting {@code table},
     * {@code schema.table}, and 3-part {@code database.schema.table} forms.
     */
    public static SchemaTable splitSchemaAndTable(String rawTable, @Nullable String defaultSchema) {
        String fallbackSchema = (defaultSchema == null || defaultSchema.isBlank())
                ? DEFAULT_SCHEMA
                : defaultSchema.trim();
        String trimmed = rawTable == null ? "" : rawTable.trim();
        int lastDot = trimmed.lastIndexOf('.');
        if (lastDot > 0 && lastDot < trimmed.length() - 1) {
            String table = trimmed.substring(lastDot + 1).trim();
            String prefix = trimmed.substring(0, lastDot).trim();
            int prevDot = prefix.lastIndexOf('.');
            String schema = prevDot >= 0 ? prefix.substring(prevDot + 1).trim() : prefix;
            if (!schema.isEmpty() && !table.isEmpty()) {
                return new SchemaTable(schema, table);
            }
        }
        return new SchemaTable(fallbackSchema, trimmed);
    }
}

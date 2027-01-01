package com.wbdata.offline.transfer.service;

import com.wbdata.sql.PostgresSchemaSupport;

import java.util.Locale;

public final class SqlIdentifierQuoter {

    public String quote(String dataSourceType, String identifier) {
        String quote = quoteChar(dataSourceType);
        return quote + requireIdentifier(identifier).replace(quote, quote + quote) + quote;
    }

    public String quoteTable(String dataSourceType, String tableName) {
        String required = requireIdentifier(tableName);
        if ("POSTGRESQL".equals(normalize(dataSourceType)) && required.contains(".")) {
            PostgresSchemaSupport.SchemaTable parts = PostgresSchemaSupport.splitSchemaAndTable(required, null);
            if (!parts.schema().isEmpty() && !parts.table().isEmpty()) {
                return quote(dataSourceType, parts.schema()) + "." + quote(dataSourceType, parts.table());
            }
        }
        return quote(dataSourceType, required);
    }

    private String quoteChar(String dataSourceType) {
        return switch (normalize(dataSourceType)) {
            case "MYSQL", "CLICKHOUSE", "HIVE" -> "`";
            case "POSTGRESQL" -> "\"";
            default -> throw new IllegalArgumentException("Unsupported data source type: " + dataSourceType);
        };
    }

    private String normalize(String dataSourceType) {
        return dataSourceType == null ? "" : dataSourceType.trim().toUpperCase(Locale.ROOT);
    }

    private String requireIdentifier(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            throw new IllegalArgumentException("SQL identifier must not be blank");
        }
        return identifier;
    }
}

package io.wbdata.kestra.jdbc;

import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.jdbc.AbstractJdbcBaseQuery;
import org.slf4j.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Dialect-, quote-, and comment-aware multi-statement SQL execution support for WB-Data JDBC Query tasks.
 */
public final class JdbcMultiStatementSupport {

    public enum SqlDialect {
        CLICKHOUSE(true, true, false, false),
        MYSQL(true, true, false, true),
        POSTGRESQL(false, false, true, true);

        final boolean hashLineComments;
        final boolean backslashEscapesInSingleQuotes;
        final boolean dollarQuotes;
        final boolean transactional;

        SqlDialect(boolean hashLineComments,
                   boolean backslashEscapesInSingleQuotes,
                   boolean dollarQuotes,
                   boolean transactional) {
            this.hashLineComments = hashLineComments;
            this.backslashEscapesInSingleQuotes = backslashEscapesInSingleQuotes;
            this.dollarQuotes = dollarQuotes;
            this.transactional = transactional;
        }
    }

    private JdbcMultiStatementSupport() {
    }

    @FunctionalInterface
    public interface SingleStatementRunner {
        AbstractJdbcBaseQuery.Output run(RunContext runContext) throws Exception;
    }

    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection get(RunContext runContext) throws Exception;
    }

    @FunctionalInterface
    public interface BeforeExecuteHook {
        void run(RunContext runContext, Connection connection) throws Exception;
    }

    public static AbstractJdbcBaseQuery.Output runWithMultiStatementSupport(
            RunContext runContext,
            Property<String> sqlProperty,
            Property<Map<String, Object>> parametersProperty,
            SqlDialect dialect,
            SingleStatementRunner singleStatementRunner,
            ConnectionSupplier connectionSupplier,
            BeforeExecuteHook beforeExecuteHook,
            SqlAwarePreparedStatement.StatementFactory statementFactory) throws Exception {
        String renderedSql = runContext.render(sqlProperty).as(String.class).orElse("");
        List<String> statements = splitStatements(renderedSql, dialect);
        if (statements.size() <= 1) {
            return singleStatementRunner.run(runContext);
        }
        Map<String, Object> parameters = runContext.render(parametersProperty).asMap(String.class, Object.class);
        return executeMultiStatement(
                runContext,
                statements,
                parameters,
                dialect,
                connectionSupplier,
                beforeExecuteHook,
                statementFactory
        );
    }

    /**
     * Splits a SQL script on top-level semicolons while respecting dialect-specific quotes,
     * PostgreSQL dollar-quoted strings, line comments ({@code --}, optional {@code #}), and block comments.
     * Trailing empty or comment-only segments are ignored.
     */
    public static List<String> splitStatements(String sql, SqlDialect dialect) {
        if (sql == null || sql.isBlank()) {
            return List.of();
        }
        SqlDialect effectiveDialect = dialect == null ? SqlDialect.MYSQL : dialect;
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean hasCodeToken = false;
        int len = sql.length();
        int i = 0;

        while (i < len) {
            char c = sql.charAt(i);
            char next = (i + 1 < len) ? sql.charAt(i + 1) : '\0';

            // Line comment: -- ...
            if (c == '-' && next == '-') {
                int start = i;
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                current.append(sql, start, i);
                continue;
            }
            // Hash line comment (MySQL / ClickHouse): # ...
            if (effectiveDialect.hashLineComments && c == '#') {
                int start = i;
                i++;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                current.append(sql, start, i);
                continue;
            }
            // Block comment: /* ... */
            if (c == '/' && next == '*') {
                int start = i;
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = (i + 1 < len) ? i + 2 : len;
                current.append(sql, start, i);
                continue;
            }
            // Quoted string / identifier: '...', "...", `...`
            if (c == '\'' || c == '"' || c == '`') {
                hasCodeToken = true;
                int start = i;
                char quote = c;
                boolean allowBackslashEscape = quote == '\'' && effectiveDialect.backslashEscapesInSingleQuotes;
                i++;
                while (i < len) {
                    char ch = sql.charAt(i);
                    if (ch == '\\' && allowBackslashEscape && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    if (ch == quote) {
                        if (i + 1 < len && sql.charAt(i + 1) == quote) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                current.append(sql, start, i);
                continue;
            }
            // PostgreSQL dollar-quoted string: $tag$...$tag$
            if (effectiveDialect.dollarQuotes && c == '$') {
                String tag = readDollarQuoteTag(sql, i);
                if (tag != null) {
                    hasCodeToken = true;
                    int endTagIdx = sql.indexOf(tag, i + tag.length());
                    int end = endTagIdx >= 0 ? endTagIdx + tag.length() : len;
                    current.append(sql, i, end);
                    i = end;
                    continue;
                }
            }
            // Top-level statement delimiter
            if (c == ';') {
                if (hasCodeToken) {
                    String trimmed = current.toString().trim();
                    if (!trimmed.isEmpty()) {
                        statements.add(trimmed);
                    }
                }
                current.setLength(0);
                hasCodeToken = false;
                i++;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                hasCodeToken = true;
            }
            current.append(c);
            i++;
        }

        if (hasCodeToken) {
            String trimmed = current.toString().trim();
            if (!trimmed.isEmpty()) {
                statements.add(trimmed);
            }
        }
        return statements;
    }

    public static AbstractJdbcBaseQuery.Output executeMultiStatement(
            RunContext runContext,
            List<String> statements,
            Map<String, Object> parameters,
            SqlDialect dialect,
            ConnectionSupplier connectionSupplier,
            BeforeExecuteHook beforeExecuteHook,
            SqlAwarePreparedStatement.StatementFactory statementFactory) throws Exception {
        Logger logger = runContext.logger();
        long startNanos = System.nanoTime();
        long totalRowsAffected = 0L;
        SqlDialect effectiveDialect = dialect == null ? SqlDialect.MYSQL : dialect;

        try (Connection connection = connectionSupplier.get(runContext)) {
            boolean managedTransaction = false;
            boolean originalAutoCommit = true;
            if (effectiveDialect.transactional) {
                try {
                    originalAutoCommit = connection.getAutoCommit();
                    if (originalAutoCommit) {
                        connection.setAutoCommit(false);
                        managedTransaction = true;
                    }
                } catch (SQLException ex) {
                    logger.debug("Skipping explicit transaction wrap for multi-statement batch: {}", ex.getMessage());
                }
            }
            try {
                if (beforeExecuteHook != null) {
                    beforeExecuteHook.run(runContext, connection);
                }
                for (int index = 0; index < statements.size(); index++) {
                    String stmtSql = statements.get(index);
                    logger.info("Executing SQL statement {}/{}", index + 1, statements.size());
                    try (PreparedStatement ps = SqlAwarePreparedStatement.prepare(connection, stmtSql, parameters, statementFactory)) {
                        boolean hasResultSet = ps.execute();
                        if (hasResultSet) {
                            try (ResultSet rs = ps.getResultSet()) {
                                while (rs != null && rs.next()) {
                                    // drain result set cleanly before next statement
                                }
                            }
                        } else {
                            long affected = readUpdateCount(ps);
                            if (affected > 0) {
                                totalRowsAffected += affected;
                            }
                        }
                    }
                }
                if (managedTransaction) {
                    connection.commit();
                }
            } catch (Exception ex) {
                if (managedTransaction) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackEx) {
                        ex.addSuppressed(rollbackEx);
                    }
                }
                throw ex;
            } finally {
                if (managedTransaction) {
                    try {
                        connection.setAutoCommit(originalAutoCommit);
                    } catch (SQLException ignored) {
                        // connection is about to be closed
                    }
                }
            }
        }

        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
        return AbstractJdbcBaseQuery.Output.builder()
                .size(totalRowsAffected)
                .rowsAffected(totalRowsAffected)
                .durationMs(durationMs)
                .build();
    }

    private static long readUpdateCount(PreparedStatement ps) throws SQLException {
        try {
            return ps.getLargeUpdateCount();
        } catch (SQLFeatureNotSupportedException | UnsupportedOperationException | AbstractMethodError ex) {
            return ps.getUpdateCount();
        }
    }

    private static String readDollarQuoteTag(String sql, int start) {
        int len = sql.length();
        int idx = start + 1;
        while (idx < len) {
            char ch = sql.charAt(idx);
            if (ch == '$') {
                return sql.substring(start, idx + 1);
            }
            if (!(Character.isLetterOrDigit(ch) || ch == '_')) {
                return null;
            }
            idx++;
        }
        return null;
    }
}

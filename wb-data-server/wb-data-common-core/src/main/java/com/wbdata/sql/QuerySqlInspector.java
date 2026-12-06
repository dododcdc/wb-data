package com.wbdata.sql;

import java.util.Locale;
import java.util.Set;

/**
 * 自助查询与异步导出 SQL 词法检查器：
 * <ul>
 *   <li>判断是否为单条非空语句（跳过引号、注释与 PostgreSQL dollar-quote 中的分号）</li>
 *   <li>识别语句引导关键字、只读查询、DDL、以及会污染连接会话状态的语句</li>
 * </ul>
 */
public final class QuerySqlInspector {

    private static final Set<String> READ_ONLY_LEADING_KEYWORDS = Set.of(
            "SELECT", "WITH", "SHOW", "DESC", "DESCRIBE", "EXPLAIN", "VALUES", "TABLE"
    );

    private static final Set<String> WRITE_OR_SIDE_EFFECT_KEYWORDS = Set.of(
            "INSERT", "UPDATE", "DELETE", "MERGE", "DROP", "TRUNCATE",
            "ALTER", "CREATE", "GRANT", "REVOKE", "COPY", "CALL", "DO", "INTO"
    );

    private static final Set<String> DDL_LEADING_KEYWORDS = Set.of(
            "CREATE", "DROP", "ALTER", "TRUNCATE", "RENAME", "COMMENT"
    );

    private static final Set<String> SESSION_MUTATING_LEADING_KEYWORDS = Set.of(
            "USE", "SET", "RESET", "BEGIN", "START", "COMMIT",
            "ROLLBACK", "SAVEPOINT", "LOCK", "UNLOCK", "PREPARE", "DEALLOCATE"
    );

    public record Inspection(
            boolean singleStatement,
            String leadingKeyword,
            boolean readOnlyQuery,
            boolean ddlStatement,
            boolean sessionMutating,
            String executableSql
    ) {
    }

    private QuerySqlInspector() {
    }

    public static Inspection inspect(String sql, String dataSourceType) {
        if (sql == null || sql.isBlank()) {
            return invalid();
        }

        boolean mysql = "MYSQL".equalsIgnoreCase(dataSourceType);
        boolean postgres = "POSTGRESQL".equalsIgnoreCase(dataSourceType);
        boolean clickhouse = "CLICKHOUSE".equalsIgnoreCase(dataSourceType);

        boolean hasToken = false;
        boolean terminated = false;
        int trailingSemicolonIndex = -1;
        String leadingKeyword = null;
        String secondKeyword = null;
        boolean hasForbiddenReadOnlyKeyword = false;

        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if ((mysql && c == '#') || (sql.startsWith("--", i)
                    && (!mysql || i + 2 == sql.length() || isMysqlCommentSpace(sql.charAt(i + 2))))) {
                while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (sql.startsWith("/*", i)) {
                if (mysql && (sql.startsWith("/*!", i) || sql.regionMatches(true, i, "/*M!", 0, 4))) {
                    return invalid();
                }
                i = skipBlockComment(sql, i + 2, postgres);
                if (i < 0) {
                    return invalid();
                }
                continue;
            }
            if (terminated) {
                return invalid();
            }
            if (c == ';') {
                if (!hasToken) {
                    return invalid();
                }
                terminated = true;
                trailingSemicolonIndex = i;
                i++;
                continue;
            }
            if (!hasToken && sql.regionMatches(true, i, "DELIMITER", 0, 9)
                    && (i + 9 == sql.length() || !isIdentifierPart(sql.charAt(i + 9)))) {
                return invalid();
            }

            hasToken = true;
            if (c == '\'' || c == '"' || (c == '`' && !postgres)) {
                boolean backslashEscape = clickhouse || (!postgres && c != '`');
                if (postgres && c == '\'' && isPostgresEscapeString(sql, i)) {
                    backslashEscape = true;
                }
                i = skipQuoted(sql, i, c, backslashEscape);
                if (i < 0) {
                    return invalid();
                }
            } else if (postgres && c == '$' && (i == 0 || !isIdentifierPart(sql.charAt(i - 1)))) {
                String delimiter = dollarDelimiter(sql, i);
                if (delimiter == null) {
                    i++;
                } else {
                    int end = sql.indexOf(delimiter, i + delimiter.length());
                    if (end < 0) {
                        return invalid();
                    }
                    i = end + delimiter.length();
                }
            } else if (isIdentifierStart(c)) {
                int start = i;
                do {
                    i++;
                } while (i < sql.length() && isIdentifierPart(sql.charAt(i)));
                String word = sql.substring(start, i).toUpperCase(Locale.ROOT);
                boolean isSecondWord = leadingKeyword != null && secondKeyword == null;
                if (leadingKeyword == null) {
                    leadingKeyword = word;
                } else if (secondKeyword == null) {
                    secondKeyword = word;
                }

                if (WRITE_OR_SIDE_EFFECT_KEYWORDS.contains(word)) {
                    boolean showCreateStatement = isSecondWord
                            && "SHOW".equals(leadingKeyword)
                            && "CREATE".equals(word);
                    if (!showCreateStatement) {
                        hasForbiddenReadOnlyKeyword = true;
                    }
                }
            } else {
                i++;
            }
        }

        if (!hasToken) {
            return invalid();
        }

        boolean readOnlyQuery = leadingKeyword != null
                && READ_ONLY_LEADING_KEYWORDS.contains(leadingKeyword)
                && !hasForbiddenReadOnlyKeyword;
        boolean ddlStatement = leadingKeyword != null
                && DDL_LEADING_KEYWORDS.contains(leadingKeyword);
        boolean sessionMutating = leadingKeyword != null
                && (SESSION_MUTATING_LEADING_KEYWORDS.contains(leadingKeyword)
                        || ("CREATE".equals(leadingKeyword)
                                && ("TEMPORARY".equals(secondKeyword) || "TEMP".equals(secondKeyword))));

        String executableSql = trailingSemicolonIndex >= 0
                ? sql.substring(0, trailingSemicolonIndex).trim()
                : sql.trim();

        return new Inspection(true, leadingKeyword, readOnlyQuery, ddlStatement, sessionMutating, executableSql);
    }

    private static Inspection invalid() {
        return new Inspection(false, null, false, false, false, "");
    }

    private static int skipQuoted(String sql, int start, char quote, boolean backslashEscape) {
        int i = start + 1;
        while (i < sql.length()) {
            char c = sql.charAt(i++);
            if (c == '\\' && backslashEscape) {
                i++;
            } else if (c == quote) {
                if (i < sql.length() && sql.charAt(i) == quote) {
                    i++;
                } else {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int skipBlockComment(String sql, int start, boolean nested) {
        int depth = 1;
        int i = start;
        while (i < sql.length()) {
            if (sql.startsWith("*/", i)) {
                i += 2;
                if (--depth == 0) {
                    return i;
                }
            } else if (nested && sql.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else {
                i++;
            }
        }
        return -1;
    }

    private static boolean isPostgresEscapeString(String sql, int quote) {
        return quote > 0 && (sql.charAt(quote - 1) == 'E' || sql.charAt(quote - 1) == 'e')
                && (quote == 1 || !isIdentifierPart(sql.charAt(quote - 2)));
    }

    private static String dollarDelimiter(String sql, int start) {
        int i = start + 1;
        if (i < sql.length() && isIdentifierStart(sql.charAt(i))) {
            do {
                i++;
            } while (i < sql.length() && (isIdentifierStart(sql.charAt(i)) || Character.isDigit(sql.charAt(i))));
        }
        return i < sql.length() && sql.charAt(i) == '$' ? sql.substring(start, i + 1) : null;
    }

    private static boolean isMysqlCommentSpace(char c) {
        return c <= ' ' || c == '\u007f';
    }

    private static boolean isIdentifierStart(char c) {
        return c == '_' || Character.isLetter(c) || c >= '\u0080';
    }

    private static boolean isIdentifierPart(char c) {
        return isIdentifierStart(c) || Character.isDigit(c) || c == '$';
    }
}

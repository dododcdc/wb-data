package com.wbdata.catalog.service;

import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量级、方言兼容的 SQL 表级血缘静态解析器（支持 MySQL / PostgreSQL / ClickHouse / HiveSQL）。
 * <ul>
 *     <li>保留引号标识符的同时剥离注释（{@code --} / {@code /* ... * /}，非 PG 方言支持 {@code #}）与字符串字面量；</li>
 *     <li>按语句独立提取读写表，避免多语句脚本产生跨语句笛卡尔积假边；</li>
 *     <li>自动识别 {@code USE db} 与 {@code WITH [RECURSIVE] cte AS [MATERIALIZED] (...)}（仅排除未限定库的 CTE 引用）。</li>
 * </ul>
 */
public final class SqlTableLineageParser {

    public record TableRef(String database, String table, boolean explicitDatabase) {
        public TableRef(String database, String table) {
            this(database, table, database != null && !database.isBlank());
        }

        public String normalizedKey() {
            return (database == null ? "" : database.trim().toLowerCase(Locale.ROOT))
                    + "."
                    + (table == null ? "" : table.trim().toLowerCase(Locale.ROOT));
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TableRef other)) return false;
            return normalizedKey().equals(other.normalizedKey());
        }

        @Override
        public int hashCode() {
            return normalizedKey().hashCode();
        }
    }

    public record StatementLineage(
            Set<TableRef> readTables,
            Set<TableRef> writeTables
    ) {
    }

    public record LineageResult(
            Set<TableRef> readTables,
            Set<TableRef> writeTables,
            List<StatementLineage> statements
    ) {
        public static final LineageResult EMPTY = new LineageResult(Set.of(), Set.of(), List.of());
    }

    private static final String IDENT_PART = "(?:`[^`]+`|\"[^\"]+\"|\\[[^\\]]+\\]|[A-Za-z0-9_$\\{\\}]+)";
    private static final String QUALIFIED_IDENT = IDENT_PART + "(?:\\s*\\.\\s*" + IDENT_PART + "){0,2}";

    private static final Pattern USE_DB_PATTERN = Pattern.compile(
            "(?is)^\\s*USE\\s+(" + IDENT_PART + ")\\s*$");

    private static final List<Pattern> WRITE_PATTERNS = List.of(
            Pattern.compile("(?is)\\bINSERT\\s+(?:OVERWRITE|INTO)\\s+(?:TABLE\\s+)?(?:IF\\s+NOT\\s+EXISTS\\s+)?(" + QUALIFIED_IDENT + ")"),
            Pattern.compile("(?is)\\bREPLACE\\s+(?:INTO\\s+)?(?:TABLE\\s+)?(" + QUALIFIED_IDENT + ")"),
            Pattern.compile("(?is)\\bMERGE\\s+(?:INTO\\s+)?(" + QUALIFIED_IDENT + ")"),
            Pattern.compile("(?is)\\bCREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:(?:GLOBAL|LOCAL)\\s+)?(?:(?:TEMPORARY|TEMP|EXTERNAL)\\s+)?(?:MATERIALIZED\\s+)?(?:TABLE|VIEW)\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(" + QUALIFIED_IDENT + ")"),
            Pattern.compile("(?is)\\bUPDATE\\s+(?:LOW_PRIORITY\\s+)?(?:IGNORE\\s+)?(?:ONLY\\s+)?(" + QUALIFIED_IDENT + ")"),
            Pattern.compile("(?is)\\bTRUNCATE\\s+(?:TABLE\\s+)?(?:ONLY\\s+)?(" + QUALIFIED_IDENT + ")"),
            Pattern.compile("(?is)\\bDELETE\\s+(?:" + IDENT_PART + "\\s+)?FROM\\s+(?:ONLY\\s+)?(" + QUALIFIED_IDENT + ")"),
            Pattern.compile("(?is)\\bALTER\\s+TABLE\\s+(?:IF\\s+EXISTS\\s+)?(?:ONLY\\s+)?(" + QUALIFIED_IDENT + ")")
    );

    private static final Pattern JOIN_PATTERN = Pattern.compile(
            "(?is)\\bJOIN\\s+(?:ONLY\\s+)?(" + QUALIFIED_IDENT + ")");

    private static final Pattern FROM_CLAUSE_PATTERN = Pattern.compile(
            "(?is)\\bFROM\\s+(?:ONLY\\s+)?(" + QUALIFIED_IDENT + "(?:\\s+(?:AS\\s+)?" + IDENT_PART + ")?(?:\\s*,\\s*(?:ONLY\\s+)?" + QUALIFIED_IDENT + "(?:\\s+(?:AS\\s+)?" + IDENT_PART + ")?)*)");

    private static final Pattern FIRST_IDENT_PATTERN = Pattern.compile(
            "^\\s*(?:ONLY\\s+)?(" + QUALIFIED_IDENT + ")", Pattern.CASE_INSENSITIVE);

    private static final Pattern CTE_HEADER_PATTERN = Pattern.compile(
            "^(" + IDENT_PART + ")\\s*(?:\\([^)]*\\)\\s*)?AS\\s+(?:(?:NOT\\s+)?MATERIALIZED\\s+)?\\(",
            Pattern.CASE_INSENSITIVE);

    private static final Set<String> IGNORED_NAMES = Set.of(
            "dual", "select", "where", "values", "lateral", "unnest", "table",
            "set", "into", "from", "join", "on", "using", "union", "all",
            "case", "when", "then", "else", "end", "and", "or", "not", "null",
            "true", "false", "as", "by", "order", "group", "having", "limit",
            "offset", "partition", "generate_series", "json_table", "system", "only"
    );

    private static final Set<String> FUNCTION_FROM_PREFIXES = Set.of(
            "extract", "substring", "trim", "position", "overlay"
    );

    private SqlTableLineageParser() {
    }

    public static LineageResult parse(@Nullable String sql, @Nullable String defaultDatabase) {
        return parse(sql, defaultDatabase, null);
    }

    public static LineageResult parse(@Nullable String sql,
                                      @Nullable String defaultDatabase,
                                      @Nullable String dataSourceType) {
        if (sql == null || sql.isBlank()) {
            return LineageResult.EMPTY;
        }
        boolean stripHashComment = !"POSTGRESQL".equalsIgnoreCase(dataSourceType);
        String sanitized = stripCommentsAndStrings(sql, stripHashComment);
        String activeDb = normalizeIdentifier(defaultDatabase);

        Set<TableRef> allReads = new LinkedHashSet<>();
        Set<TableRef> allWrites = new LinkedHashSet<>();
        List<StatementLineage> stmtResults = new ArrayList<>();

        for (String statement : splitStatements(sanitized)) {
            String trimmed = statement.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Matcher useMatcher = USE_DB_PATTERN.matcher(trimmed);
            if (useMatcher.matches()) {
                String nextDb = normalizeIdentifier(useMatcher.group(1));
                if (!nextDb.isEmpty()) {
                    activeDb = nextDb;
                }
                continue;
            }

            Set<String> ctes = extractCteNames(trimmed);
            Set<TableRef> stmtReads = new LinkedHashSet<>();
            Set<TableRef> stmtWrites = new LinkedHashSet<>();
            Set<String> deleteTargets = new LinkedHashSet<>();

            for (Pattern writePattern : WRITE_PATTERNS) {
                Matcher m = writePattern.matcher(trimmed);
                while (m.find()) {
                    TableRef ref = parseTableRef(m.group(1), activeDb);
                    if (ref != null && !isUnqualifiedCte(ref, ctes)) {
                        stmtWrites.add(ref);
                        if (writePattern.pattern().contains("DELETE")) {
                            deleteTargets.add(ref.normalizedKey());
                        }
                    }
                }
            }

            Matcher joinMatcher = JOIN_PATTERN.matcher(trimmed);
            while (joinMatcher.find()) {
                TableRef ref = parseTableRef(joinMatcher.group(1), activeDb);
                if (ref != null && !isUnqualifiedCte(ref, ctes)) {
                    stmtReads.add(ref);
                }
            }

            Matcher fromMatcher = FROM_CLAUSE_PATTERN.matcher(trimmed);
            while (fromMatcher.find()) {
                if (isInsideFunctionFrom(trimmed, fromMatcher.start())) {
                    continue;
                }
                if (isDeleteFrom(trimmed, fromMatcher.start())) {
                    continue;
                }
                String clause = fromMatcher.group(1);
                for (String part : clause.split(",")) {
                    Matcher idMatcher = FIRST_IDENT_PATTERN.matcher(part);
                    if (idMatcher.find()) {
                        TableRef ref = parseTableRef(idMatcher.group(1), activeDb);
                        if (ref != null && !isUnqualifiedCte(ref, ctes) && !deleteTargets.contains(ref.normalizedKey())) {
                            stmtReads.add(ref);
                        }
                    }
                }
            }

            if (!stmtReads.isEmpty() || !stmtWrites.isEmpty()) {
                allReads.addAll(stmtReads);
                allWrites.addAll(stmtWrites);
                stmtResults.add(new StatementLineage(stmtReads, stmtWrites));
            }
        }

        return new LineageResult(allReads, allWrites, List.copyOf(stmtResults));
    }

    public static String inferLayer(@Nullable String tableName) {
        if (tableName == null || tableName.isBlank()) {
            return "OTHER";
        }
        String lower = normalizeIdentifier(tableName).toLowerCase(Locale.ROOT);
        if (lower.startsWith("ods_") || lower.startsWith("ods-") || lower.equals("ods")) {
            return "ODS";
        }
        if (lower.startsWith("dwd_") || lower.startsWith("dwd-") || lower.equals("dwd")) {
            return "DWD";
        }
        if (lower.startsWith("dws_") || lower.startsWith("dws-") || lower.equals("dws")) {
            return "DWS";
        }
        if (lower.startsWith("ads_") || lower.startsWith("ads-") || lower.startsWith("dm_") || lower.startsWith("app_")) {
            return "ADS";
        }
        if (lower.startsWith("dim_") || lower.startsWith("dim-")) {
            return "DIM";
        }
        if (lower.startsWith("tmp_") || lower.startsWith("temp_") || lower.startsWith("stg_")) {
            return "TMP";
        }
        return "OTHER";
    }

    static Set<String> extractCteNames(String statement) {
        Set<String> ctes = new LinkedHashSet<>();
        Matcher withMatcher = Pattern.compile("(?is)\\bWITH\\s+(?:RECURSIVE\\s+)?").matcher(statement);
        if (!withMatcher.find()) {
            return ctes;
        }
        int pos = withMatcher.end();
        int len = statement.length();
        while (pos < len) {
            while (pos < len && Character.isWhitespace(statement.charAt(pos))) {
                pos++;
            }
            Matcher nameMatcher = CTE_HEADER_PATTERN.matcher(statement.substring(pos));
            if (!nameMatcher.find()) {
                break;
            }
            String cteName = normalizeIdentifier(nameMatcher.group(1)).toLowerCase(Locale.ROOT);
            if (!cteName.isEmpty()) {
                ctes.add(cteName);
            }
            pos += nameMatcher.end() - 1;
            int depth = 0;
            while (pos < len) {
                char ch = statement.charAt(pos);
                if (ch == '(') {
                    depth++;
                } else if (ch == ')') {
                    depth--;
                    if (depth == 0) {
                        pos++;
                        break;
                    }
                }
                pos++;
            }
            while (pos < len && Character.isWhitespace(statement.charAt(pos))) {
                pos++;
            }
            if (pos < len && statement.charAt(pos) == ',') {
                pos++;
            } else {
                break;
            }
        }
        return ctes;
    }

    private static boolean isUnqualifiedCte(TableRef ref, Set<String> ctes) {
        return !ref.explicitDatabase()
                && !ctes.isEmpty()
                && ctes.contains(ref.table().toLowerCase(Locale.ROOT));
    }

    private static boolean isDeleteFrom(String statement, int fromStart) {
        int i = fromStart - 1;
        while (i >= 0 && Character.isWhitespace(statement.charAt(i))) {
            i--;
        }
        // Check immediate preceding token (handles `DELETE FROM` and MySQL `DELETE alias FROM`)
        int end1 = i + 1;
        while (i >= 0 && (Character.isLetterOrDigit(statement.charAt(i)) || statement.charAt(i) == '_' || statement.charAt(i) == '`')) {
            i--;
        }
        String word1 = normalizeIdentifier(statement.substring(i + 1, end1)).toLowerCase(Locale.ROOT);
        if ("delete".equals(word1)) {
            return true;
        }
        while (i >= 0 && Character.isWhitespace(statement.charAt(i))) {
            i--;
        }
        int end2 = i + 1;
        while (i >= 0 && Character.isLetter(statement.charAt(i))) {
            i--;
        }
        String word2 = statement.substring(i + 1, end2).toLowerCase(Locale.ROOT);
        return "delete".equals(word2);
    }

    private static boolean isInsideFunctionFrom(String statement, int fromStart) {
        int depth = 0;
        for (int i = fromStart - 1; i >= 0; i--) {
            char ch = statement.charAt(i);
            if (ch == ')') {
                depth++;
            } else if (ch == '(') {
                if (depth == 0) {
                    int end = i;
                    int j = i - 1;
                    while (j >= 0 && Character.isWhitespace(statement.charAt(j))) {
                        j--;
                        end = j + 1;
                    }
                    while (j >= 0 && (Character.isLetterOrDigit(statement.charAt(j)) || statement.charAt(j) == '_')) {
                        j--;
                    }
                    String fn = statement.substring(j + 1, end).toLowerCase(Locale.ROOT);
                    return FUNCTION_FROM_PREFIXES.contains(fn);
                }
                depth--;
            }
        }
        return false;
    }

    @Nullable
    public static TableRef parseTableRef(@Nullable String raw, @Nullable String activeDb) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] parts = raw.trim().split("\\s*\\.\\s*");
        String db;
        String tbl;
        boolean explicitDb;
        if (parts.length == 1) {
            db = activeDb == null ? "" : activeDb;
            tbl = normalizeIdentifier(parts[0]);
            explicitDb = false;
        } else if (parts.length == 2) {
            db = normalizeIdentifier(parts[0]);
            tbl = normalizeIdentifier(parts[1]);
            explicitDb = !db.isEmpty();
        } else {
            db = normalizeIdentifier(parts[parts.length - 2]);
            tbl = normalizeIdentifier(parts[parts.length - 1]);
            explicitDb = !db.isEmpty();
        }
        if (tbl.isEmpty()) {
            return null;
        }
        String lowerTbl = tbl.toLowerCase(Locale.ROOT);
        if (IGNORED_NAMES.contains(lowerTbl) || lowerTbl.matches("^\\d+$")) {
            return null;
        }
        return new TableRef(db, tbl, explicitDb);
    }

    public static String normalizeIdentifier(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '`' && last == '`') || (first == '"' && last == '"') || (first == '[' && last == ']')) {
                s = s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    static String stripCommentsAndStrings(String sql, boolean stripHashComment) {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : '\0';
            if (c == '`' || c == '"') {
                // Preserve quoted identifiers intact so comment markers inside them aren't stripped
                char quote = c;
                out.append(c);
                i++;
                while (i < n) {
                    char q = sql.charAt(i);
                    out.append(q);
                    i++;
                    if (q == quote) {
                        if (i < n && sql.charAt(i) == quote) {
                            out.append(quote);
                            i++;
                        } else {
                            break;
                        }
                    }
                }
            } else if (c == '-' && next == '-') {
                i += 2;
                while (i < n && sql.charAt(i) != '\n') {
                    i++;
                }
                out.append(' ');
            } else if (stripHashComment && c == '#') {
                i++;
                while (i < n && sql.charAt(i) != '\n') {
                    i++;
                }
                out.append(' ');
            } else if (c == '/' && next == '*') {
                i += 2;
                while (i + 1 < n && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(n, i + 2);
                out.append(' ');
            } else if (c == '\'') {
                i++;
                while (i < n) {
                    if (sql.charAt(i) == '\\' && i + 1 < n) {
                        i += 2;
                    } else if (sql.charAt(i) == '\'' && i + 1 < n && sql.charAt(i + 1) == '\'') {
                        i += 2;
                    } else if (sql.charAt(i) == '\'') {
                        i++;
                        break;
                    } else {
                        i++;
                    }
                }
                out.append(" '' ");
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static List<String> splitStatements(String sanitized) {
        List<String> list = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int parenDepth = 0;
        for (int i = 0; i < sanitized.length(); i++) {
            char c = sanitized.charAt(i);
            if (c == '(') {
                parenDepth++;
            } else if (c == ')' && parenDepth > 0) {
                parenDepth--;
            } else if (c == ';' && parenDepth == 0) {
                list.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        if (current.length() > 0) {
            list.add(current.toString());
        }
        return list;
    }
}

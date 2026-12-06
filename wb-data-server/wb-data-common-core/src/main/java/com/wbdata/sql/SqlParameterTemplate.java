package com.wbdata.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Compiles or renders WB-Data SQL value placeholders using shared lexical rules.
 */
public final class SqlParameterTemplate {

    private SqlParameterTemplate() {
    }

    public static Compilation compile(String sql) {
        List<String> parameterNames = new ArrayList<>();
        String jdbcSql = render(sql, name -> {
            parameterNames.add(name);
            return "?";
        });
        return new Compilation(jdbcSql, List.copyOf(parameterNames));
    }

    // The callback must return a safe SQL value expression, never an identifier or raw user input.
    public static String render(String sql, Function<String, String> renderParameter) {
        Objects.requireNonNull(renderParameter, "renderParameter");
        if (sql == null || sql.isEmpty()) {
            return "";
        }

        StringBuilder renderedSql = new StringBuilder(sql.length());
        int index = 0;
        while (index < sql.length()) {
            char current = sql.charAt(index);
            if (current == '\'' || current == '"' || current == '`') {
                int end = SqlLexicalScanner.skipQuoted(sql, index, current);
                rejectTemplateInQuotedText(sql, index, end);
                renderedSql.append(sql, index, end);
                index = end;
            } else if (current == '-' && SqlLexicalScanner.hasNext(sql, index, '-')) {
                int end = SqlLexicalScanner.skipLineComment(sql, index + 2);
                renderedSql.append(sql, index, end);
                index = end;
            } else if (current == '#') {
                int end = SqlLexicalScanner.skipLineComment(sql, index + 1);
                renderedSql.append(sql, index, end);
                index = end;
            } else if (current == '/' && SqlLexicalScanner.hasNext(sql, index, '*')) {
                int end = SqlLexicalScanner.skipBlockComment(sql, index + 2);
                renderedSql.append(sql, index, end);
                index = end;
            } else if (current == '^' && SqlLexicalScanner.hasNext(sql, index, '[')) {
                index = readTemplateParameter(sql, index, renderedSql, renderParameter);
            } else if (current == '$') {
                int end = SqlLexicalScanner.skipDollarQuote(sql, index);
                if (end != index) {
                    rejectTemplateInQuotedText(sql, index, end);
                    renderedSql.append(sql, index, end);
                    index = end;
                } else {
                    renderedSql.append(current);
                    index++;
                }
            } else {
                renderedSql.append(current);
                index++;
            }
        }
        return renderedSql.toString();
    }

    private static int readTemplateParameter(String sql,
                                             int marker,
                                             StringBuilder renderedSql,
                                             Function<String, String> renderParameter) {
        int start = marker + 2;
        if (start >= sql.length() || !SqlLexicalScanner.isAsciiLetter(sql.charAt(start))) {
            throw syntax("参数引用必须以英文字母开头", marker);
        }
        int end = readNameEnd(sql, start);
        if (end >= sql.length() || sql.charAt(end) != ']') {
            throw syntax("参数引用必须使用 ^[name] 格式", marker);
        }
        String name = validateName(sql, start, end, marker);
        renderedSql.append(Objects.requireNonNull(renderParameter.apply(name), "Rendered parameter: " + name));
        return end + 1;
    }

    private static String validateName(String sql, int start, int end, int position) {
        if (end < sql.length() && Character.isLetterOrDigit(sql.charAt(end))) {
            throw syntax("参数键只能包含英文字母、数字和下划线", position);
        }
        String name = sql.substring(start, end);
        if (name.length() > 64) {
            throw new IllegalArgumentException("参数键长度不能超过 64: " + name);
        }
        return name;
    }

    private static int readNameEnd(String sql, int start) {
        int end = start + 1;
        while (end < sql.length() && SqlLexicalScanner.isIdentifierPart(sql.charAt(end))) {
            end++;
        }
        return end;
    }

    private static void rejectTemplateInQuotedText(String sql, int start, int end) {
        int placeholder = sql.indexOf("^[", start);
        if (placeholder >= 0 && placeholder < end) {
            throw syntax("参数占位符不能位于引号内，请移除占位符两侧的引号", placeholder);
        }
    }

    private static IllegalArgumentException syntax(String message, int position) {
        return new IllegalArgumentException(message + "，位置: " + position);
    }

    public record Compilation(String jdbcSql, List<String> parameterNames) {
    }
}

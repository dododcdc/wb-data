package com.wbdata.sql;

/**
 * Shared SQL lexical scanning primitives for template compilation and script parameter rendering.
 */
public final class SqlLexicalScanner {

    private SqlLexicalScanner() {
    }

    public static int skipQuoted(String sql, int opening, char quote) {
        int index = opening + 1;
        while (index < sql.length()) {
            char current = sql.charAt(index);
            if (current == '\\' && index + 1 < sql.length()) {
                index += 2;
            } else if (current == quote) {
                if (index + 1 < sql.length() && sql.charAt(index + 1) == quote) {
                    index += 2;
                } else {
                    return index + 1;
                }
            } else {
                index++;
            }
        }
        return index;
    }

    public static int skipLineComment(String sql, int start) {
        int newline = sql.indexOf('\n', start);
        return newline < 0 ? sql.length() : newline + 1;
    }

    public static int skipBlockComment(String sql, int start) {
        int depth = 1;
        int index = start;
        while (index < sql.length() && depth > 0) {
            if (sql.charAt(index) == '/' && hasNext(sql, index, '*')) {
                depth++;
                index += 2;
            } else if (sql.charAt(index) == '*' && hasNext(sql, index, '/')) {
                depth--;
                index += 2;
            } else {
                index++;
            }
        }
        return index;
    }

    public static int skipDollarQuote(String sql, int opening) {
        int tagEnd = sql.indexOf('$', opening + 1);
        if (tagEnd < 0) {
            return opening;
        }
        String tagBody = sql.substring(opening + 1, tagEnd);
        if (!tagBody.isEmpty() && !isDollarTag(tagBody)) {
            return opening;
        }
        String delimiter = sql.substring(opening, tagEnd + 1);
        int closing = sql.indexOf(delimiter, tagEnd + 1);
        return closing < 0 ? sql.length() : closing + delimiter.length();
    }

    public static boolean hasNext(String sql, int index, char expected) {
        return index + 1 < sql.length() && sql.charAt(index + 1) == expected;
    }

    public static boolean isIdentifierPart(char value) {
        return isAsciiLetter(value) || value >= '0' && value <= '9' || value == '_';
    }

    public static boolean isAsciiLetter(char value) {
        return value >= 'A' && value <= 'Z' || value >= 'a' && value <= 'z';
    }

    private static boolean isDollarTag(String tag) {
        if (!(isAsciiLetter(tag.charAt(0)) || tag.charAt(0) == '_')) {
            return false;
        }
        for (int index = 1; index < tag.length(); index++) {
            if (!isIdentifierPart(tag.charAt(index))) {
                return false;
            }
        }
        return true;
    }
}

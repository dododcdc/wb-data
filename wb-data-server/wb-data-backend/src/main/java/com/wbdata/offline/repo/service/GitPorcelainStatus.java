package com.wbdata.offline.repo.service;

import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * 严格的 `git status --porcelain=v2 -z` NUL 分段解析器（绝不按换行 split，绝不 C 引号反转义）。
 *
 * 真实 `git status --porcelain=v2 -z`（git 2.56 实测）格式顺序：
 * - 头记录：`# branch.oid <oid>\0` 等，占 1 个 NUL 字段；
 * - 普通记录：`1 <XY> <sub> <mH> <mI> <mW> <hH> <hI> <path>\0`，首字段前 8 个空格分隔元数据，剩余全部属于 path（含空格/引号/换行）；
 * - 重命名记录：`2 <XY> <sub> <mH> <mI> <mW> <hH> <hI> <X><score> <newPath>\0<origPath>\0`，占 **2 个 NUL 字段**，
 *   第一个 NUL 字段末尾空格后是**新路径 newPath**，紧随的下一个 NUL 字段才是**原路径 origPath**（与非 -z 的 `path\torigPath` 直觉不同，务必按游标消费两个字段防止后续记录串位）；
 * - 冲突记录：`u <xy> <sub> <m1> <m2> <m3> <mW> <h1> <h2> <h3> <path>\0`（10 个空格后 remainder 为 path）；
 * - 未跟踪/忽略记录：`? <path>\0` / `! <path>\0`。
 */
final class GitPorcelainStatus {

    record Entry(char kind, String raw, String xy, String path, @Nullable String origPath) {
        char x() {
            return xy != null && xy.length() == 2 ? xy.charAt(0) : '.';
        }

        char y() {
            return xy != null && xy.length() == 2 ? xy.charAt(1) : '.';
        }

        boolean isUnmerged() {
            if (kind == 'u') {
                return true;
            }
            char x = x();
            char y = y();
            return x == 'U' || y == 'U' || (x == 'A' && y == 'A') || (x == 'D' && y == 'D');
        }
    }

    private GitPorcelainStatus() {
    }

    static List<Entry> parse(String nulOutput) {
        if (nulOutput == null || nulOutput.isEmpty()) {
            return List.of();
        }
        List<String> tokens = splitNul(nulOutput);
        List<Entry> entries = new ArrayList<>(tokens.size());
        int i = 0;
        while (i < tokens.size()) {
            String token = tokens.get(i);
            if (token.isEmpty()) {
                i++;
                continue;
            }
            char kind = token.charAt(0);
            switch (kind) {
                case '#' -> {
                    entries.add(new Entry('#', token, "", "", null));
                    i++;
                }
                case '1' -> {
                    requirePrefixSpace(token, 1);
                    String[] parts = token.split(" ", 9);
                    requireFields(parts, 9, token);
                    String xy = parts[1];
                    requireXy(xy, token);
                    entries.add(new Entry('1', token, xy, parts[8], null));
                    i++;
                }
                case '2' -> {
                    requirePrefixSpace(token, 1);
                    String[] parts = token.split(" ", 10);
                    requireFields(parts, 10, token);
                    String xy = parts[1];
                    requireXy(xy, token);
                    // 关键：重命名占两个 NUL 字段，无条件消费下一个字段作为 origPath（origPath 自身可能以 "1 " 开头也不能误判为下一条记录）
                    if (i + 1 >= tokens.size()) {
                        throw new IllegalArgumentException("porcelain v2 -z 重命名记录缺少 origPath 字段");
                    }
                    String origPath = tokens.get(i + 1);
                    entries.add(new Entry('2', token, xy, parts[9], origPath));
                    i += 2;
                }
                case 'u' -> {
                    requirePrefixSpace(token, 1);
                    String[] parts = token.split(" ", 11);
                    requireFields(parts, 11, token);
                    String xy = parts[1];
                    requireXy(xy, token);
                    entries.add(new Entry('u', token, xy, parts[10], null));
                    i++;
                }
                case '?', '!' -> {
                    requirePrefixSpace(token, 1);
                    entries.add(new Entry(kind, token, kind == '?' ? "??" : "!!", token.substring(2), null));
                    i++;
                }
                default -> throw new IllegalArgumentException("无法识别的 porcelain v2 -z 记录首字符: " + kind);
            }
        }
        return entries;
    }

    private static List<String> splitNul(String raw) {
        List<String> tokens = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '\u0000') {
                tokens.add(raw.substring(start, i));
                start = i + 1;
            }
        }
        if (start < raw.length()) {
            tokens.add(raw.substring(start));
        }
        return tokens;
    }

    private static void requirePrefixSpace(String token, int spaceIndex) {
        if (token.length() <= spaceIndex || token.charAt(spaceIndex) != ' ') {
            throw new IllegalArgumentException("porcelain v2 -z 记录头格式非法");
        }
    }

    private static void requireFields(String[] parts, int expected, String token) {
        if (parts.length != expected) {
            throw new IllegalArgumentException("porcelain v2 -z 记录字段数异常: " + parts.length);
        }
    }

    private static void requireXy(String xy, String token) {
        if (xy.length() != 2) {
            throw new IllegalArgumentException("porcelain v2 -z XY 状态长度异常");
        }
    }
}

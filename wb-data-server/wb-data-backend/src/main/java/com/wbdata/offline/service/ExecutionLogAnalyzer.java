package com.wbdata.offline.service;

import com.wbdata.offline.execution.dto.ExecutionLogEntry;
import com.wbdata.offline.execution.dto.ExecutionTaskRun;
import com.wbdata.offline.kestra.KestraLogEntry;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 离线执行日志与错误摘要分析器（纯无状态深模块）：
 * 封装敏感信息脱敏、根因错误优先级排序、任务级/编排级错误提取以及日志条目的过滤转换。
 */
final class ExecutionLogAnalyzer {

    private static final String FLOW_DAG_TASK_ID = "flow_dag";
    private static final String PARALLEL_TASK_PREFIX = "parallel_";
    private static final Set<String> ABNORMAL_TERMINAL_STATES = Set.of("FAILED", "WARNING", "KILLED", "CANCELLED");
    private static final Set<String> NORMAL_TERMINAL_STATES = Set.of("SUCCESS", "SKIPPED");
    private static final Set<String> UNEXECUTED_WAITING_STATES = Set.of("QUEUED", "CREATED");
    private static final String REDACTED = "***";
    private static final int MAX_ERROR_SUMMARY_LENGTH = 240;

    private static final Pattern URL_CREDENTIAL_PATTERN =
            Pattern.compile("(://)([^/\\s\"'<>]+)@");
    private static final String SENSITIVE_HEADER_NAMES =
            "(?:(?<![a-zA-Z0-9_/])Authorization|(?<![a-zA-Z0-9_/-])X-WB-Data-Internal-Token)";
    private static final String SENSITIVE_KEY_NAME =
            "(?<![a-zA-Z0-9_./:-])[a-zA-Z0-9_.-]*"
                    + "(?:password|passwd|secret|token)(?:[_-]?(?:key|value|val|str|id|hash|\\d+))?"
                    + "(?![a-zA-Z0-9_.-])";
    private static final Pattern SENSITIVE_PREFIX_PATTERN = Pattern.compile(
            "(?i)(?:(" + SENSITIVE_HEADER_NAMES + ")|(" + SENSITIVE_KEY_NAME + "))(?:\\\\\"|[\"'])?[ \\t]*[=:][ \\t]*");
    private static final String[] AUTH_SCHEMES = {
            "Bearer", "Basic", "Digest", "Token", "Api-Key", "Api_Key", "ApiKey", "OAuth"
    };
    private static final Pattern NOISE_ERROR_LINE_PATTERN = Pattern.compile(
            "(?i)(?:^(?:"
                    + "SLF4J:|log4j:|WARNING:|Connecting to jdbc:|Connected to:|Closing:|Driver:|Transaction isolation:"
                    + "|Picked up JAVA_TOOL_OPTIONS|OpenJDK\\b|at\\s+[A-Za-z0-9_.$]+\\(|\\.\\.\\.\\s+\\d+\\s+more\\b"
                    + "|Command failed with exit code\\b|Process exited with\\b"
                    + "|\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?\\s+(?:\\[[^\\]]*\\]\\s+)?(?:WARN|INFO|DEBUG|TRACE)\\b"
                    + "|\\[(?:WARN|INFO|DEBUG|TRACE)\\]"
                    + ")|\\b(?:WARN|WARNING)\\s+\\[)");
    private static final Pattern ROOT_CAUSE_ERROR_PATTERN = Pattern.compile(
            "(?i)(?:^|\\b)(?:Caused by:|ErrorDescription:|FAILED:|Error:)");
    private static final Pattern SPECIFIC_EXCEPTION_PATTERN = Pattern.compile(
            "(?i)(?:ParseException|SemanticException|PSQLException|SQLException|ClickHouseException|SeaTunnelRuntimeException|SeaTunnelException|RuntimeException:|IllegalStateException:|IllegalArgumentException:)");

    private enum ErrorSummaryPriority {
        NOISE,
        GENERIC,
        SPECIFIC_EXCEPTION,
        ROOT_CAUSE
    }

    boolean isUserTaskId(@Nullable String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        String normalized = taskId.trim();
        return !FLOW_DAG_TASK_ID.equals(normalized)
                && !normalized.startsWith(PARALLEL_TASK_PREFIX);
    }

    boolean isAbnormalTerminalStatus(@Nullable String status) {
        return status != null && ABNORMAL_TERMINAL_STATES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    boolean isUnexecutedWaitingStatus(@Nullable String status) {
        return status != null && UNEXECUTED_WAITING_STATES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    List<ExecutionLogEntry> toExecutionLogEntries(@Nullable List<KestraLogEntry> logs) {
        if (logs == null || logs.isEmpty()) {
            return List.of();
        }
        return logs.stream()
                .filter(Objects::nonNull)
                .map(ExecutionLogAnalyzer::toExecutionLogEntry)
                .toList();
    }

    List<ExecutionLogEntry> filterTaskOrFallbackErrorLogs(@Nullable List<KestraLogEntry> allLogs,
                                                          String normalizedTaskId) {
        if (allLogs == null || allLogs.isEmpty()) {
            return List.of();
        }
        List<ExecutionLogEntry> matched = allLogs.stream()
                .filter(entry -> entry != null && normalizedTaskId.equals(entry.taskId()))
                .map(ExecutionLogAnalyzer::toExecutionLogEntry)
                .toList();
        if (!matched.isEmpty()) {
            return matched;
        }
        return allLogs.stream()
                .filter(ExecutionLogAnalyzer::isFallbackOrchestrationErrorLog)
                .map(ExecutionLogAnalyzer::toExecutionLogEntry)
                .toList();
    }

    Map<String, String> extractTaskErrorMessages(List<KestraLogEntry> logs, @Nullable String internalToken) {
        Map<String, List<String>> candidatesByTask = new LinkedHashMap<>();
        for (KestraLogEntry entry : logs) {
            if (entry == null || !isErrorLevel(entry.level()) || entry.taskId() == null || entry.taskId().isBlank()) {
                continue;
            }
            String summary = normalizeErrorSummary(entry.message(), internalToken);
            if (summary != null) {
                candidatesByTask.computeIfAbsent(entry.taskId(), ignored -> new ArrayList<>()).add(summary);
            }
        }
        Map<String, String> messages = new LinkedHashMap<>();
        candidatesByTask.forEach((taskId, candidates) -> {
            String best = selectBestErrorSummary(candidates);
            if (best != null) {
                messages.put(taskId, best);
            }
        });
        return messages;
    }

    @Nullable
    String resolveExecutionErrorSummary(List<ExecutionTaskRun> taskRuns,
                                        List<KestraLogEntry> executionLogs,
                                        @Nullable String internalToken) {
        for (ExecutionTaskRun run : taskRuns) {
            if (run.errorMessage() != null && !run.errorMessage().isBlank()) {
                return run.errorMessage();
            }
        }
        List<String> orchestrationCandidates = new ArrayList<>();
        for (KestraLogEntry entry : executionLogs) {
            if (entry != null
                    && isErrorLevel(entry.level())
                    && !isUserTaskId(entry.taskId())) {
                String summary = normalizeErrorSummary(entry.message(), internalToken);
                if (summary != null) {
                    orchestrationCandidates.add(summary);
                }
            }
        }
        String orchestrationSummary = selectBestErrorSummary(orchestrationCandidates);
        if (orchestrationSummary != null) {
            return orchestrationSummary;
        }
        Map<String, String> latestTaskStatusById = new LinkedHashMap<>();
        for (ExecutionTaskRun run : taskRuns) {
            if (run != null && run.taskId() != null && !run.taskId().isBlank()) {
                latestTaskStatusById.put(run.taskId().trim(), run.status());
            }
        }
        List<String> fallbackCandidates = new ArrayList<>();
        for (KestraLogEntry entry : executionLogs) {
            if (entry != null && isErrorLevel(entry.level())) {
                String taskId = entry.taskId();
                if (taskId != null && !taskId.isBlank()
                        && isNormalTerminalStatus(latestTaskStatusById.get(taskId.trim()))) {
                    continue;
                }
                String summary = normalizeErrorSummary(entry.message(), internalToken);
                if (summary != null) {
                    fallbackCandidates.add(summary);
                }
            }
        }
        return selectBestErrorSummary(fallbackCandidates);
    }

    String sanitizeErrorSummary(String raw, @Nullable String internalToken) {
        String sanitized = raw;
        if (internalToken != null && !internalToken.isBlank()) {
            sanitized = sanitized.replace(internalToken, REDACTED);
            String trimmedToken = internalToken.trim();
            if (!trimmedToken.equals(internalToken)) {
                sanitized = sanitized.replace(trimmedToken, REDACTED);
            }
        }
        sanitized = URL_CREDENTIAL_PATTERN.matcher(sanitized).replaceAll("$1" + REDACTED + "@");
        return redactSensitiveValues(sanitized);
    }

    @Nullable
    private String normalizeErrorSummary(@Nullable String raw, @Nullable String internalToken) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String sanitized = sanitizeErrorSummary(raw, internalToken);
        String singleLine = sanitized.replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll(" {2,}", " ")
                .trim();
        if (singleLine.isEmpty()) {
            return null;
        }
        if (singleLine.length() <= MAX_ERROR_SUMMARY_LENGTH) {
            return singleLine;
        }
        int cut = MAX_ERROR_SUMMARY_LENGTH - 3;
        if (cut > 0 && Character.isHighSurrogate(singleLine.charAt(cut - 1))) {
            cut--;
        }
        return singleLine.substring(0, cut).stripTrailing() + "...";
    }

    @Nullable
    private String selectBestErrorSummary(List<String> candidates) {
        String best = null;
        ErrorSummaryPriority bestPriority = null;
        for (String candidate : candidates) {
            ErrorSummaryPriority priority = classifyErrorSummaryPriority(candidate);
            boolean preferLaterDeepCause = priority == ErrorSummaryPriority.ROOT_CAUSE
                    && bestPriority == ErrorSummaryPriority.ROOT_CAUSE
                    && candidate.regionMatches(true, 0, "Caused by:", 0, "Caused by:".length());
            if (bestPriority == null || priority.ordinal() > bestPriority.ordinal() || preferLaterDeepCause) {
                best = candidate;
                bestPriority = priority;
            }
        }
        return best;
    }

    private ErrorSummaryPriority classifyErrorSummaryPriority(String summary) {
        if (NOISE_ERROR_LINE_PATTERN.matcher(summary).find()) {
            return ErrorSummaryPriority.NOISE;
        }
        if (ROOT_CAUSE_ERROR_PATTERN.matcher(summary).find()) {
            return ErrorSummaryPriority.ROOT_CAUSE;
        }
        if (SPECIFIC_EXCEPTION_PATTERN.matcher(summary).find()) {
            return ErrorSummaryPriority.SPECIFIC_EXCEPTION;
        }
        return ErrorSummaryPriority.GENERIC;
    }

    private static ExecutionLogEntry toExecutionLogEntry(KestraLogEntry entry) {
        return new ExecutionLogEntry(entry.timestamp(), entry.taskId(), entry.level(), entry.message());
    }

    private static boolean isNormalTerminalStatus(@Nullable String status) {
        return status != null && NORMAL_TERMINAL_STATES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private static boolean isErrorLevel(@Nullable String level) {
        return level != null && "ERROR".equalsIgnoreCase(level.trim());
    }

    private static boolean isFallbackOrchestrationErrorLog(@Nullable KestraLogEntry entry) {
        if (entry == null || !isErrorLevel(entry.level())) {
            return false;
        }
        String entryTaskId = entry.taskId();
        return entryTaskId == null || entryTaskId.isBlank() || FLOW_DAG_TASK_ID.equals(entryTaskId.trim());
    }

    private String redactSensitiveValues(String text) {
        int length = text.length();
        Matcher matcher = SENSITIVE_PREFIX_PATTERN.matcher(text);
        StringBuilder result = null;
        int cursor = 0;
        while (cursor < length && matcher.find(cursor)) {
            int valueStart = matcher.end();
            boolean isHeader = matcher.start(1) >= 0;
            if (result == null) {
                result = new StringBuilder(length);
            }
            result.append(text, cursor, valueStart);
            cursor = scanAndAppendRedactedValue(text, valueStart, isHeader, result);
        }
        if (result == null) {
            return text;
        }
        result.append(text, cursor, length);
        return result.toString();
    }

    private int scanAndAppendRedactedValue(String text, int valueStart, boolean isHeader, StringBuilder out) {
        int length = text.length();
        if (valueStart >= length) {
            return length;
        }
        char first = text.charAt(valueStart);
        if (first == '\\' && valueStart + 1 < length && text.charAt(valueStart + 1) == '"') {
            return scanEscapedDoubleQuotedValue(text, valueStart, out);
        }
        if (first == '"' || first == '\'') {
            return scanQuotedValue(text, valueStart, first, out);
        }
        return scanUnquotedValue(text, valueStart, isHeader, out);
    }

    private int scanEscapedDoubleQuotedValue(String text, int valueStart, StringBuilder out) {
        int length = text.length();
        int contentStart = valueStart + 2;
        int i = contentStart;
        int contentEnd = length;
        int afterValue = length;
        boolean closed = false;

        while (i < length) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' || c == '"') {
                contentEnd = i;
                afterValue = i;
                break;
            }
            if (c == '\\') {
                int bsStart = i;
                while (i < length && text.charAt(i) == '\\') {
                    i++;
                }
                int bsCount = i - bsStart;
                if (i < length && text.charAt(i) == '"') {
                    if (bsCount % 2 == 0) {
                        contentEnd = i;
                        afterValue = i;
                        break;
                    }
                    if (bsCount % 4 == 1) {
                        contentEnd = i - 1;
                        afterValue = i + 1;
                        closed = true;
                        break;
                    }
                    i++;
                }
                continue;
            }
            i++;
        }

        if (contentEnd == contentStart) {
            out.append(text, valueStart, afterValue);
        } else {
            out.append("\\\"").append(REDACTED);
            if (closed) {
                out.append("\\\"");
            }
        }
        return afterValue;
    }

    private int scanQuotedValue(String text, int valueStart, char quoteChar, StringBuilder out) {
        int length = text.length();
        int contentStart = valueStart + 1;
        int i = contentStart;
        int contentEnd = length;
        int afterValue = length;
        boolean closed = false;

        while (i < length) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n') {
                contentEnd = i;
                afterValue = i;
                break;
            }
            if (c == '\\') {
                if (i + 1 < length && text.charAt(i + 1) != '\r' && text.charAt(i + 1) != '\n') {
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (c == quoteChar) {
                contentEnd = i;
                afterValue = i + 1;
                closed = true;
                break;
            }
            i++;
        }

        if (contentEnd == contentStart) {
            out.append(text, valueStart, afterValue);
        } else {
            out.append(quoteChar).append(REDACTED);
            if (closed) {
                out.append(quoteChar);
            }
        }
        return afterValue;
    }

    private int scanUnquotedValue(String text, int valueStart, boolean isHeader, StringBuilder out) {
        int length = text.length();
        int scanStart = valueStart;
        if (isHeader) {
            int afterScheme = matchAuthSchemeEnd(text, valueStart);
            if (afterScheme > valueStart && afterScheme < length) {
                char afterChar = text.charAt(afterScheme);
                if (afterChar == '\\' && afterScheme + 1 < length && text.charAt(afterScheme + 1) == '"') {
                    out.append(text, valueStart, afterScheme);
                    return scanEscapedDoubleQuotedValue(text, afterScheme, out);
                }
                if (afterChar == '"' || afterChar == '\'') {
                    out.append(text, valueStart, afterScheme);
                    return scanQuotedValue(text, afterScheme, afterChar, out);
                }
                if (!isUnquotedValueStop(afterChar, true)) {
                    scanStart = afterScheme;
                }
            }
        }
        int end = scanStart;
        while (end < length && !isUnquotedValueStop(text.charAt(end), isHeader)) {
            end++;
        }
        if (end == scanStart) {
            return valueStart;
        }
        out.append(REDACTED);
        return end;
    }

    private static int matchAuthSchemeEnd(String text, int start) {
        int length = text.length();
        for (String scheme : AUTH_SCHEMES) {
            int schemeLen = scheme.length();
            if (start + schemeLen < length && text.regionMatches(true, start, scheme, 0, schemeLen)) {
                int pos = start + schemeLen;
                if (text.charAt(pos) == ' ' || text.charAt(pos) == '\t') {
                    while (pos < length && (text.charAt(pos) == ' ' || text.charAt(pos) == '\t')) {
                        pos++;
                    }
                    return pos;
                }
            }
        }
        return -1;
    }

    private static boolean isUnquotedValueStop(char c, boolean isHeader) {
        if (Character.isWhitespace(c)) {
            return true;
        }
        return switch (c) {
            case ',', ';', '\'', '"', ']', '}', ')' -> true;
            case '&' -> !isHeader;
            default -> false;
        };
    }
}

package com.wbdata.audit.service;

import com.wbdata.audit.dto.SecurityAuditLogResponse;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;

final class SecurityAuditCsvExporter {

    private static final String UTF8_BOM = "\uFEFF";
    private static final String HEADER = "ID,时间,事件类型,操作人ID,操作人账号,操作人姓名,目标资源,结果,详情,Trace ID\r\n";
    private static final DateTimeFormatter CSV_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private SecurityAuditCsvExporter() {
    }

    static StringBuilder newBuilder() {
        StringBuilder csv = new StringBuilder(4096);
        csv.append(UTF8_BOM).append(HEADER);
        return csv;
    }

    static void appendRow(StringBuilder csv, SecurityAuditLogResponse item) {
        csv.append(csvCell(item.id() == null ? "" : String.valueOf(item.id()))).append(',')
                .append(csvCell(item.createdAt() == null ? "" : CSV_TIME_FORMATTER.format(item.createdAt()))).append(',')
                .append(csvCell(item.event())).append(',')
                .append(csvCell(item.actorUserId() == null ? "" : String.valueOf(item.actorUserId()))).append(',')
                .append(csvCell(item.actorUsername())).append(',')
                .append(csvCell(item.actorDisplayName())).append(',')
                .append(csvCell(item.target())).append(',')
                .append(csvCell(item.result())).append(',')
                .append(csvCell(item.detail())).append(',')
                .append(csvCell(item.traceId()))
                .append("\r\n");
    }

    static byte[] toBytes(StringBuilder csv) {
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String csvCell(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String safe = neutralizeCsvFormula(raw);
        boolean needsQuotes = false;
        for (int i = 0; i < safe.length(); i++) {
            char c = safe.charAt(i);
            if (c == ',' || c == '"' || c == '\n' || c == '\r') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return safe;
        }
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    static String neutralizeCsvFormula(String value) {
        String singleLine = value.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ');
        int firstNonWs = 0;
        while (firstNonWs < singleLine.length() && Character.isWhitespace(singleLine.charAt(firstNonWs))) {
            firstNonWs++;
        }
        if (firstNonWs < singleLine.length()) {
            char lead = singleLine.charAt(firstNonWs);
            if (lead == '=' || lead == '+' || lead == '@') {
                return "'" + singleLine;
            }
            if (lead == '-' && singleLine.length() - firstNonWs > 1) {
                return "'" + singleLine;
            }
        }
        if (!singleLine.isEmpty() && singleLine.charAt(0) == '\t') {
            return "'" + singleLine;
        }
        return singleLine;
    }
}

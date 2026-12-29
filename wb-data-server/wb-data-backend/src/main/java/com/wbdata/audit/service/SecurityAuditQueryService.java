package com.wbdata.audit.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wbdata.audit.dto.SecurityAuditLogResponse;
import com.wbdata.audit.dto.SecurityAuditQuery;
import com.wbdata.audit.entity.WbSecurityAuditLog;
import com.wbdata.audit.mapper.WbSecurityAuditLogMapper;
import com.wbdata.common.dto.PageResult;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class SecurityAuditQueryService {

    static final int DEFAULT_PAGE_SIZE = 30;
    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_KEYWORD_LENGTH = 128;
    static final int MAX_ACTOR_MATCHES = 200;
    static final int EXPORT_BATCH_SIZE = 1_000;
    static final int MAX_EXPORT_ROWS = 10_000;

    private static final String UTF8_BOM = "\uFEFF";
    private static final DateTimeFormatter CSV_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> ALLOWED_RESULTS = Set.of("SUCCESS", "FAILED", "DENIED", "BLOCKED");

    private final WbSecurityAuditLogMapper auditLogMapper;
    private final WbUserMapper userMapper;

    public PageResult<SecurityAuditLogResponse> listLogs(SecurityAuditQuery query) {
        int safePage = Math.max(query.page(), 1);
        int safeSize = query.size() <= 0 ? DEFAULT_PAGE_SIZE : Math.min(query.size(), MAX_PAGE_SIZE);

        Optional<LambdaQueryWrapper<WbSecurityAuditLog>> maybeWrapper = buildFilterWrapper(query);
        if (maybeWrapper.isEmpty()) {
            PageResult<SecurityAuditLogResponse> empty = new PageResult<>();
            empty.setRecords(List.of());
            empty.setTotal(0L);
            empty.setSize(safeSize);
            empty.setCurrent(safePage);
            empty.setPages(0L);
            return empty;
        }

        Page<WbSecurityAuditLog> rawPage = auditLogMapper.selectPage(new Page<>(safePage, safeSize), maybeWrapper.get());
        List<WbSecurityAuditLog> records = rawPage.getRecords();
        Map<Long, WbUser> usersById = resolveActors(records);

        return PageResult.of(rawPage).convert(entity -> toResponse(entity, usersById));
    }

    public byte[] exportCsv(SecurityAuditQuery query) {
        Optional<LambdaQueryWrapper<WbSecurityAuditLog>> maybeWrapper = buildFilterWrapper(query);
        StringBuilder csv = new StringBuilder(4096);
        csv.append(UTF8_BOM);
        csv.append("ID,时间,事件类型,操作人ID,操作人账号,操作人姓名,目标资源,结果,详情,Trace ID\r\n");

        if (maybeWrapper.isEmpty()) {
            return csv.toString().getBytes(StandardCharsets.UTF_8);
        }

        int exported = 0;
        int page = 1;
        while (exported < MAX_EXPORT_ROWS) {
            int remaining = MAX_EXPORT_ROWS - exported;
            int batchSize = Math.min(EXPORT_BATCH_SIZE, remaining);
            Page<WbSecurityAuditLog> batch = auditLogMapper.selectPage(
                    new Page<>(page, batchSize, false),
                    maybeWrapper.get());
            List<WbSecurityAuditLog> rows = batch.getRecords();
            if (rows == null || rows.isEmpty()) {
                break;
            }
            Map<Long, WbUser> usersById = resolveActors(rows);
            for (WbSecurityAuditLog entity : rows) {
                SecurityAuditLogResponse item = toResponse(entity, usersById);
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
                exported++;
            }
            if (rows.size() < batchSize) {
                break;
            }
            page++;
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Optional<LambdaQueryWrapper<WbSecurityAuditLog>> buildFilterWrapper(SecurityAuditQuery query) {
        String event = query.event();
        String result = query.result();
        Long actorUserId = query.actorUserId();
        String actorKeyword = query.actorKeyword();
        String keyword = query.keyword();
        String startTime = query.startTime();
        String endTime = query.endTime();

        LambdaQueryWrapper<WbSecurityAuditLog> wrapper = new LambdaQueryWrapper<>();

        if (event != null && !event.isBlank()) {
            wrapper.eq(WbSecurityAuditLog::getEvent, event.trim());
        }
        if (result != null && !result.isBlank()) {
            String normalizedResult = result.trim().toUpperCase(Locale.ROOT);
            if (!ALLOWED_RESULTS.contains(normalizedResult)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的结果筛选值: " + result);
            }
            wrapper.eq(WbSecurityAuditLog::getResult, normalizedResult);
        }
        if (actorUserId != null) {
            wrapper.eq(WbSecurityAuditLog::getActorUserId, actorUserId);
        } else if (actorKeyword != null && !actorKeyword.isBlank()) {
            List<Long> matchedUserIds = findMatchingActorIds(actorKeyword);
            if (matchedUserIds.isEmpty()) {
                return Optional.empty();
            }
            wrapper.in(WbSecurityAuditLog::getActorUserId, matchedUserIds);
        }

        LocalDateTime start = parseDateTimeParam(startTime, "startTime");
        LocalDateTime end = parseDateTimeParam(endTime, "endTime");
        if (start != null && end != null && start.isAfter(end)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "开始时间不能晚于结束时间");
        }
        if (start != null) {
            wrapper.ge(WbSecurityAuditLog::getCreatedAt, start);
        }
        if (end != null) {
            wrapper.le(WbSecurityAuditLog::getCreatedAt, end);
        }

        if (keyword != null && !keyword.isBlank()) {
            String trimmed = keyword.trim();
            String bounded = trimmed.length() > MAX_KEYWORD_LENGTH ? trimmed.substring(0, MAX_KEYWORD_LENGTH) : trimmed;
            String likePattern = "%" + escapeLike(bounded) + "%";
            wrapper.and(q -> q
                    .apply("event LIKE {0} ESCAPE '\\\\'", likePattern)
                    .or()
                    .apply("target LIKE {0} ESCAPE '\\\\'", likePattern)
                    .or()
                    .apply("detail LIKE {0} ESCAPE '\\\\'", likePattern)
                    .or()
                    .apply("trace_id LIKE {0} ESCAPE '\\\\'", likePattern));
        }

        wrapper.orderByDesc(WbSecurityAuditLog::getCreatedAt)
                .orderByDesc(WbSecurityAuditLog::getId);
        return Optional.of(wrapper);
    }

    private List<Long> findMatchingActorIds(String actorKeyword) {
        String trimmed = actorKeyword.trim();
        String bounded = trimmed.length() > MAX_KEYWORD_LENGTH ? trimmed.substring(0, MAX_KEYWORD_LENGTH) : trimmed;
        String likePattern = "%" + escapeLike(bounded) + "%";
        QueryWrapper<WbUser> userWrapper = new QueryWrapper<WbUser>()
                .select("id")
                .and(q -> q
                        .apply("username LIKE {0} ESCAPE '\\\\'", likePattern)
                        .or()
                        .apply("display_name LIKE {0} ESCAPE '\\\\'", likePattern))
                .last("LIMIT " + MAX_ACTOR_MATCHES);
        List<WbUser> matched = userMapper.selectList(userWrapper);
        if (matched == null || matched.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(matched.size());
        for (WbUser user : matched) {
            if (user != null && user.getId() != null) {
                ids.add(user.getId());
            }
        }
        return ids;
    }

    private static SecurityAuditLogResponse toResponse(WbSecurityAuditLog entity, Map<Long, WbUser> usersById) {
        WbUser actor = entity.getActorUserId() != null ? usersById.get(entity.getActorUserId()) : null;
        return SecurityAuditLogResponse.from(
                entity,
                actor != null ? actor.getUsername() : null,
                actor != null ? actor.getDisplayName() : null
        );
    }

    private Map<Long, WbUser> resolveActors(List<WbSecurityAuditLog> records) {
        if (records == null || records.isEmpty()) {
            return Map.of();
        }
        Set<Long> userIds = records.stream()
                .map(WbSecurityAuditLog::getActorUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (userIds.isEmpty()) {
            return Map.of();
        }
        List<WbUser> users = userMapper.selectBatchIds(userIds);
        if (users == null || users.isEmpty()) {
            return Map.of();
        }
        Map<Long, WbUser> map = new HashMap<>(users.size());
        for (WbUser user : users) {
            if (user != null && user.getId() != null) {
                map.put(user.getId(), user);
            }
        }
        return map;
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

    private static String neutralizeCsvFormula(String value) {
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '@' || first == '\t' || first == '\r') {
            return "'" + value;
        }
        if (first == '-' && value.length() > 1) {
            return "'" + value;
        }
        return value;
    }

    static LocalDateTime parseDateTimeParam(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return LocalDateTime.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(trimmed)
                        .atZoneSameInstant(ZoneId.systemDefault())
                        .toLocalDateTime();
            } catch (DateTimeParseException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "无效的时间格式（" + fieldName + "），请使用 ISO-8601 格式");
            }
        }
    }

    static String escapeLike(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }
}

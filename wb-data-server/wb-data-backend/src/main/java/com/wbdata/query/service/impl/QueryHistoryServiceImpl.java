package com.wbdata.query.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wbdata.common.dto.PageResult;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.query.dto.QueryHistoryItemResponse;
import com.wbdata.query.entity.WbQueryHistory;
import com.wbdata.query.mapper.WbQueryHistoryMapper;
import com.wbdata.query.service.QueryHistoryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Locale;

@Slf4j
@Service
public class QueryHistoryServiceImpl implements QueryHistoryService {

    static final int DEFAULT_PAGE_SIZE = 30;
    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_KEYWORD_LENGTH = 200;
    static final int MAX_SQL_LENGTH = 65_536;
    static final int MAX_ERROR_LENGTH = 2_000;
    static final int MAX_NAME_LENGTH = 128;
    static final int MAX_TYPE_LENGTH = 32;
    static final int CLEANUP_BATCH_SIZE = 1_000;
    static final int MAX_CLEANUP_BATCHES_PER_RUN = 200;

    private final WbQueryHistoryMapper queryHistoryMapper;
    private final int retentionDays;

    public QueryHistoryServiceImpl(
            WbQueryHistoryMapper queryHistoryMapper,
            @Value("${wbdata.query.history.retention-days:90}") int retentionDays) {
        this.queryHistoryMapper = queryHistoryMapper;
        this.retentionDays = Math.max(retentionDays, 1);
    }

    @Override
    public void recordSuccess(Long groupId,
                              Long userId,
                              DataSource dataSource,
                              String database,
                              String sql,
                              long executionTimeMs,
                              Integer rowCount) {
        record(groupId, userId, dataSource, database, sql, STATUS_SUCCESS, executionTimeMs, rowCount, null);
    }

    @Override
    public void recordFailure(Long groupId,
                              Long userId,
                              DataSource dataSource,
                              String database,
                              String sql,
                              long executionTimeMs,
                              String errorMessage) {
        record(groupId, userId, dataSource, database, sql, STATUS_FAILED, executionTimeMs, null, errorMessage);
    }

    @Override
    public PageResult<QueryHistoryItemResponse> listHistory(Long groupId,
                                                            Long userId,
                                                            Long dataSourceId,
                                                            String status,
                                                            String keyword,
                                                            int page,
                                                            int size) {
        int safePage = Math.max(page, 1);
        int safeSize = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        String normalizedStatus = normalizeStatusFilter(status);
        String normalizedKeyword = keyword == null ? "" : truncate(keyword.trim(), MAX_KEYWORD_LENGTH);

        LambdaQueryWrapper<WbQueryHistory> wrapper = new LambdaQueryWrapper<WbQueryHistory>()
                .eq(WbQueryHistory::getGroupId, groupId)
                .eq(WbQueryHistory::getUserId, userId);

        if (dataSourceId != null) {
            wrapper.eq(WbQueryHistory::getDatasourceId, dataSourceId);
        }
        if (normalizedStatus != null) {
            wrapper.eq(WbQueryHistory::getStatus, normalizedStatus);
        }
        if (!normalizedKeyword.isEmpty()) {
            String likePattern = "%" + escapeLikeKeyword(normalizedKeyword) + "%";
            wrapper.and(q -> q
                    .apply("sql_text LIKE {0} ESCAPE '\\\\'", likePattern)
                    .or()
                    .apply("datasource_name LIKE {0} ESCAPE '\\\\'", likePattern)
                    .or()
                    .apply("database_name LIKE {0} ESCAPE '\\\\'", likePattern));
        }

        wrapper.orderByDesc(WbQueryHistory::getExecutedAt)
                .orderByDesc(WbQueryHistory::getId);

        Page<WbQueryHistory> pageParam = new Page<>(safePage, safeSize);
        return PageResult.of(queryHistoryMapper.selectPage(pageParam, wrapper))
                .convert(QueryHistoryItemResponse::from);
    }

    @Override
    public void deleteHistory(Long groupId, Long userId, Long historyId) {
        if (historyId == null || historyId <= 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "查询历史记录不存在");
        }
        int deleted = queryHistoryMapper.delete(new LambdaQueryWrapper<WbQueryHistory>()
                .eq(WbQueryHistory::getId, historyId)
                .eq(WbQueryHistory::getGroupId, groupId)
                .eq(WbQueryHistory::getUserId, userId));
        if (deleted <= 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "查询历史记录不存在");
        }
    }

    @Override
    public int clearHistory(Long groupId, Long userId) {
        return queryHistoryMapper.delete(new LambdaQueryWrapper<WbQueryHistory>()
                .eq(WbQueryHistory::getGroupId, groupId)
                .eq(WbQueryHistory::getUserId, userId));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.wbdata.common.concurrency.DistributedLockExecutor distributedLockExecutor;

    @Scheduled(cron = "${wbdata.query.history.cleanup-cron:0 30 3 * * *}")
    public void cleanupExpiredHistoryScheduled() {
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:query-history-cleanup",
                    java.time.Duration.ofMinutes(10),
                    java.time.Duration.ofSeconds(30),
                    this::cleanupExpiredHistory);
            return;
        }
        cleanupExpiredHistory();
    }

    @Override
    public int cleanupExpiredHistory() {
        try {
            LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
            int totalDeleted = 0;
            for (int batch = 0; batch < MAX_CLEANUP_BATCHES_PER_RUN; batch++) {
                int deleted = queryHistoryMapper.deleteExecutedBeforeBatch(cutoff, CLEANUP_BATCH_SIZE);
                if (deleted <= 0) {
                    break;
                }
                totalDeleted += deleted;
                if (deleted < CLEANUP_BATCH_SIZE) {
                    break;
                }
            }
            if (totalDeleted > 0) {
                log.info("已清理过期自助查询历史记录: count={}, retentionDays={}", totalDeleted, retentionDays);
            }
            return totalDeleted;
        } catch (RuntimeException ex) {
            log.warn("清理过期自助查询历史失败，已忽略: error={}", ex.getMessage());
            return 0;
        }
    }

    private void record(Long groupId,
                        Long userId,
                        DataSource dataSource,
                        String database,
                        String sql,
                        String status,
                        long executionTimeMs,
                        Integer rowCount,
                        String errorMessage) {
        if (groupId == null || userId == null || dataSource == null || sql == null || sql.isBlank()) {
            return;
        }
        try {
            WbQueryHistory entity = new WbQueryHistory();
            entity.setGroupId(groupId);
            entity.setUserId(userId);
            entity.setDatasourceId(dataSource.getId());
            entity.setDatasourceName(truncate(resolveDataSourceName(dataSource), MAX_NAME_LENGTH));
            entity.setDatasourceType(truncateNullable(dataSource.getType(), MAX_TYPE_LENGTH));
            entity.setDatabaseName(truncateNullable(database, MAX_NAME_LENGTH));
            entity.setSqlText(truncate(sql.trim(), MAX_SQL_LENGTH));
            entity.setStatus(status);
            entity.setExecutionTimeMs(Math.max(0L, executionTimeMs));
            entity.setRowCount(rowCount);
            entity.setErrorMessage(truncateNullable(errorMessage, MAX_ERROR_LENGTH));
            entity.setExecutedAt(LocalDateTime.now());
            queryHistoryMapper.insert(entity);
        } catch (RuntimeException ex) {
            log.warn("记录自助查询历史失败，已忽略: groupId={}, userId={}, dataSourceId={}, error={}",
                    groupId, userId, dataSource.getId(), ex.getMessage());
        }
    }

    private static String normalizeStatusFilter(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (STATUS_SUCCESS.equals(normalized) || STATUS_FAILED.equals(normalized)) {
            return normalized;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的查询状态筛选值: " + status);
    }

    private static String resolveDataSourceName(DataSource dataSource) {
        if (dataSource.getName() != null && !dataSource.getName().isBlank()) {
            return dataSource.getName().trim();
        }
        return dataSource.getId() != null ? "数据源 #" + dataSource.getId() : "未知数据源";
    }

    static String escapeLikeKeyword(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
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

    static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        int cut = maxLength;
        if (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) {
            cut--;
        }
        return value.substring(0, cut);
    }

    private static String truncateNullable(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return truncate(trimmed, maxLength);
    }
}

package com.wbdata.alert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.dto.AlertDeliveryLogItemResponse;
import com.wbdata.alert.dto.AlertDeliveryLogPageResponse;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.enums.AlertDeliveryStatus;
import com.wbdata.alert.enums.AlertEventType;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertSendResult;
import com.wbdata.alert.sender.AlertWebhookSender;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class AlertDeliveryService {

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final WbAlertDeliveryLogMapper deliveryLogMapper;
    private final AlertWebhookSender webhookSender;
    private final AlertProperties alertProperties;
    private final ThreadPoolExecutor dispatchExecutor;

    public AlertDeliveryService(WbAlertDeliveryLogMapper deliveryLogMapper,
                                AlertWebhookSender webhookSender,
                                AlertProperties alertProperties) {
        this.deliveryLogMapper = deliveryLogMapper;
        this.webhookSender = webhookSender;
        this.alertProperties = alertProperties;
        this.dispatchExecutor = new ThreadPoolExecutor(
                2,
                8,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(500),
                r -> {
                    Thread t = new Thread(r, "wb-alert-dispatch");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    @PreDestroy
    public void shutdown() {
        dispatchExecutor.shutdown();
        try {
            if (!dispatchExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                dispatchExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            dispatchExecutor.shutdownNow();
        }
    }

    public AlertDeliveryLogPageResponse listDeliveries(Long groupId,
                                                       @Nullable String eventType,
                                                       @Nullable String status,
                                                       @Nullable Long ruleId,
                                                       @Nullable String keyword,
                                                       @Nullable Instant from,
                                                       @Nullable Instant to,
                                                       @Nullable Integer page,
                                                       @Nullable Integer pageSize) {
        int safePage = page == null || page < 1 ? DEFAULT_PAGE : page;
        int safePageSize = pageSize == null || pageSize < 1
                ? DEFAULT_PAGE_SIZE
                : Math.min(pageSize, MAX_PAGE_SIZE);

        LambdaQueryWrapper<WbAlertDeliveryLog> query = new LambdaQueryWrapper<WbAlertDeliveryLog>()
                .eq(WbAlertDeliveryLog::getGroupId, groupId)
                .orderByDesc(WbAlertDeliveryLog::getTriggeredAt)
                .orderByDesc(WbAlertDeliveryLog::getId);

        AlertEventType parsedEvent = AlertEventType.parse(eventType);
        if (parsedEvent != null) {
            query.eq(WbAlertDeliveryLog::getEventType, parsedEvent.name());
        }
        AlertDeliveryStatus parsedStatus = AlertDeliveryStatus.parse(status);
        if (parsedStatus != null) {
            query.eq(WbAlertDeliveryLog::getStatus, parsedStatus.name());
        }
        if (ruleId != null) {
            query.eq(WbAlertDeliveryLog::getRuleId, ruleId);
        }
        if (from != null) {
            query.ge(WbAlertDeliveryLog::getTriggeredAt, LocalDateTime.ofInstant(from, ZoneId.systemDefault()));
        }
        if (to != null) {
            query.le(WbAlertDeliveryLog::getTriggeredAt, LocalDateTime.ofInstant(to, ZoneId.systemDefault()));
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            query.and(w -> w
                    .like(WbAlertDeliveryLog::getFlowName, kw)
                    .or().like(WbAlertDeliveryLog::getFlowPath, kw)
                    .or().like(WbAlertDeliveryLog::getRuleNameSnapshot, kw)
                    .or().like(WbAlertDeliveryLog::getChannelNameSnapshot, kw)
                    .or().like(WbAlertDeliveryLog::getExecutionId, kw));
        }

        Page<WbAlertDeliveryLog> resultPage = deliveryLogMapper.selectPage(new Page<>(safePage, safePageSize), query);
        List<AlertDeliveryLogItemResponse> items = resultPage.getRecords().stream()
                .map(AlertDeliveryService::toItemResponse)
                .toList();
        return new AlertDeliveryLogPageResponse(items, resultPage.getTotal(), safePage, safePageSize);
    }

    public void dispatchAsync(WbAlertDeliveryLog logEntry,
                              AlertChannelService.DecryptedChannel channel,
                              AlertPayloadFormatter.PreparedRequest prepared) {
        try {
            dispatchExecutor.execute(() -> deliverWithRetry(logEntry, channel, prepared));
        } catch (RejectedExecutionException ex) {
            log.warn("告警发送队列已满，放弃发送 deliveryLogId={}", logEntry.getId());
            logEntry.setStatus(AlertDeliveryStatus.FAILED.name());
            logEntry.setErrorMessage("告警发送队列已满，请检查下游通知服务响应速度");
            logEntry.setSentAt(LocalDateTime.now());
            deliveryLogMapper.updateById(logEntry);
        }
    }

    void deliverWithRetry(WbAlertDeliveryLog logEntry,
                          AlertChannelService.DecryptedChannel channel,
                          AlertPayloadFormatter.PreparedRequest prepared) {
        int maxRetries = Math.max(0, alertProperties.getMaxRetries());
        AlertSendResult lastResult = AlertSendResult.fail(null, "未执行发送");
        int retriesUsed = 0;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            retriesUsed = attempt;
            lastResult = webhookSender.send(channel.channelType(), prepared);
            if (lastResult.success()) {
                break;
            }
            if (attempt < maxRetries) {
                sleepQuietly((attempt + 1) * 1000L);
            }
        }

        logEntry.setStatus(lastResult.success() ? AlertDeliveryStatus.SUCCESS.name() : AlertDeliveryStatus.FAILED.name());
        logEntry.setRetryCount(retriesUsed);
        logEntry.setHttpStatus(lastResult.httpStatus());
        logEntry.setErrorMessage(lastResult.errorMessage());
        logEntry.setSentAt(LocalDateTime.now());
        try {
            deliveryLogMapper.updateById(logEntry);
        } catch (RuntimeException ex) {
            log.error("更新告警发送日志失败 deliveryLogId={}", logEntry.getId(), ex);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.wbdata.common.concurrency.DistributedLockExecutor distributedLockExecutor;

    @Scheduled(cron = "${wbdata.alert.cleanup-cron:0 40 3 * * *}")
    public void cleanupExpiredDeliveryLogsScheduled() {
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:alert-delivery-cleanup",
                    java.time.Duration.ofMinutes(10),
                    java.time.Duration.ofSeconds(30),
                    this::cleanupExpiredDeliveryLogs);
            return;
        }
        cleanupExpiredDeliveryLogs();
    }

    public void cleanupExpiredDeliveryLogs() {
        int retentionDays = Math.max(1, alertProperties.getDeliveryRetentionDays());
        LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
        try {
            int deleted = deliveryLogMapper.deleteOlderThan(cutoff);
            if (deleted > 0) {
                log.info("清理过期告警发送记录完成: deleted={}, retentionDays={}", deleted, retentionDays);
            }
        } catch (RuntimeException ex) {
            log.warn("清理过期告警发送记录失败: {}", ex.getMessage());
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static AlertDeliveryLogItemResponse toItemResponse(WbAlertDeliveryLog entity) {
        return new AlertDeliveryLogItemResponse(
                entity.getId(),
                entity.getGroupId(),
                entity.getRuleId(),
                entity.getRuleNameSnapshot(),
                entity.getChannelId(),
                entity.getChannelNameSnapshot(),
                entity.getChannelType(),
                entity.getEventType(),
                entity.getBranch(),
                entity.getFlowId(),
                entity.getFlowPath(),
                entity.getFlowName(),
                entity.getExecutionId(),
                entity.getOwnerName(),
                entity.getStatus(),
                entity.getRetryCount() == null ? 0 : entity.getRetryCount(),
                entity.getHttpStatus(),
                entity.getErrorMessage(),
                entity.getPayloadSummary(),
                entity.getTriggeredAt(),
                entity.getSentAt()
        );
    }
}

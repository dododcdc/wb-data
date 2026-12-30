package com.wbdata.audit.service;

import com.wbdata.audit.entity.WbSecurityAuditLog;
import com.wbdata.audit.mapper.WbSecurityAuditLogMapper;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.common.observability.SecurityAuditRecord;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 安全审计日志异步落库与定期留存清理服务。
 * <p>
 * 使用单线程有界队列异步写入 MySQL，保证数据库抖动或突发流量不会阻塞业务请求线程或造成内存膨胀；
 * 当队列饱和或写库异常时，标准输出 AUDIT 日志仍已记录，此处仅降级告警不抛异常。
 */
@Slf4j
@Service
public class SecurityAuditPersistenceService {

    static final int DEFAULT_QUEUE_CAPACITY = 4_096;
    static final int CLEANUP_BATCH_SIZE = 1_000;
    static final int MAX_CLEANUP_BATCHES_PER_RUN = 200;

    private final WbSecurityAuditLogMapper auditLogMapper;
    private final int retentionDays;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final AtomicLong droppedCount = new AtomicLong(0);

    @Autowired
    public SecurityAuditPersistenceService(
            WbSecurityAuditLogMapper auditLogMapper,
            @Value("${wbdata.security.audit.retention-days:180}") int retentionDays) {
        this(auditLogMapper, retentionDays, createBoundedExecutor(DEFAULT_QUEUE_CAPACITY), true);
    }

    SecurityAuditPersistenceService(WbSecurityAuditLogMapper auditLogMapper,
                                    int retentionDays,
                                    ExecutorService executor,
                                    boolean ownsExecutor) {
        this.auditLogMapper = auditLogMapper;
        this.retentionDays = Math.max(retentionDays, 1);
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
    }

    @PostConstruct
    void registerSink() {
        SecurityAuditLogger.registerSink(this::enqueue);
    }

    @PreDestroy
    void shutdown() {
        SecurityAuditLogger.clearSink();
        if (!ownsExecutor) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void enqueue(SecurityAuditRecord record) {
        if (record == null) {
            return;
        }
        try {
            executor.execute(() -> persist(record));
        } catch (RejectedExecutionException ex) {
            long dropped = droppedCount.incrementAndGet();
            if (dropped == 1 || dropped % 100 == 0) {
                log.warn("安全审计日志落库队列已满，已累计丢弃 {} 条写库任务（标准 AUDIT 日志已保留）", dropped);
            }
        }
    }

    void persist(SecurityAuditRecord record) {
        try {
            WbSecurityAuditLog entity = new WbSecurityAuditLog();
            entity.setEvent(record.event());
            entity.setActorUserId(record.actorUserId());
            entity.setTarget(record.target());
            entity.setResult(record.result());
            entity.setDetail(record.detail());
            entity.setTraceId(record.traceId());
            entity.setCreatedAt(record.createdAt() != null ? record.createdAt() : LocalDateTime.now());
            auditLogMapper.insert(entity);
        } catch (RuntimeException ex) {
            log.warn("写入安全审计日志表失败，已降级保留标准 AUDIT 日志: event={}, error={}",
                    record.event(), ex.getMessage());
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.wbdata.common.concurrency.DistributedLockExecutor distributedLockExecutor;

    @Scheduled(cron = "${wbdata.security.audit.cleanup-cron:0 45 3 * * *}")
    public void cleanupExpiredLogsScheduled() {
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:audit-log-cleanup",
                    java.time.Duration.ofMinutes(10),
                    java.time.Duration.ofSeconds(30),
                    this::cleanupExpiredLogs);
            return;
        }
        cleanupExpiredLogs();
    }

    public int cleanupExpiredLogs() {
        try {
            LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
            int totalDeleted = 0;
            for (int batch = 0; batch < MAX_CLEANUP_BATCHES_PER_RUN; batch++) {
                int deleted = auditLogMapper.deleteCreatedBeforeBatch(cutoff, CLEANUP_BATCH_SIZE);
                if (deleted <= 0) {
                    break;
                }
                totalDeleted += deleted;
                if (deleted < CLEANUP_BATCH_SIZE) {
                    break;
                }
            }
            if (totalDeleted > 0) {
                log.info("已清理过期安全审计日志: count={}, retentionDays={}", totalDeleted, retentionDays);
            }
            return totalDeleted;
        } catch (RuntimeException ex) {
            log.warn("清理过期安全审计日志失败，已忽略: error={}", ex.getMessage());
            return 0;
        }
    }

    long getDroppedCount() {
        return droppedCount.get();
    }

    private static ExecutorService createBoundedExecutor(int capacity) {
        return new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "wb-security-audit-writer");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }
}

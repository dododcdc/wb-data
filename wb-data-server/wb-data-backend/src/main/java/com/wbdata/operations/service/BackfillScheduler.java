package com.wbdata.operations.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 批量补数后台推进调度器：无活跃批次时仅一次轻量查询即返回，零 Kestra 调用开销。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BackfillScheduler {

    private final BackfillService backfillService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Value("${wbdata.backfill.enabled:true}")
    private boolean enabled;

    @Scheduled(
            initialDelayString = "${wbdata.backfill.scan-initial-delay-ms:10000}",
            fixedDelayString = "${wbdata.backfill.scan-fixed-delay-ms:5000}"
    )
    public void tick() {
        if (!enabled) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            backfillService.advanceActiveBatches();
        } catch (RuntimeException ex) {
            log.warn("批量补数后台推进异常: {}", ex.getMessage());
        } finally {
            running.set(false);
        }
    }
}

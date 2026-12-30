package com.wbdata.offline.kestra;

import com.wbdata.common.concurrency.DistributedLockExecutor;
import com.wbdata.offline.config.KestraPurgeProperties;
import com.wbdata.offline.config.OfflineKestraProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 将 WB-Data 托管的 Kestra 自动 Purge 定时维护流幂等同步到 Kestra。
 * <p>
 * 后端启动后延迟首次执行；若 Kestra 尚未就绪则记录告警并由定时任务自动重试，绝不阻塞后端启动。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KestraPurgeFlowSynchronizer {

    private final KestraClient kestraClient;
    private final OfflineKestraProperties kestraProperties;
    private final KestraPurgeProperties purgeProperties;

    private final AtomicBoolean synced = new AtomicBoolean(false);
    @Autowired(required = false)
    private DistributedLockExecutor distributedLockExecutor;

    @Scheduled(
            initialDelayString = "${wbdata.offline.kestra.purge.sync-initial-delay-ms:15000}",
            fixedDelayString = "${wbdata.offline.kestra.purge.sync-retry-delay-ms:300000}"
    )
    public void reconcileIfNeeded() {
        if (synced.get()) {
            return;
        }
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:kestra-purge-sync",
                    Duration.ofMinutes(2),
                    Duration.ofSeconds(30),
                    this::reconcile);
            return;
        }
        reconcile();
    }

    public boolean reconcile() {
        if (!hasKestraCredentials()) {
            log.debug("未配置完整的 Kestra 访问凭据，跳过自动 Purge 维护流同步");
            return false;
        }
        String namespace = purgeProperties.effectiveNamespace();
        String flowId = purgeProperties.effectiveFlowId();
        try {
            if (purgeProperties.isEnabled()) {
                String source = KestraPurgeFlowBuilder.build(purgeProperties);
                kestraClient.upsertFlow(source);
                synced.set(true);
                log.info("已同步 Kestra 自动 Purge 维护流: {}/{} (cron={}, retentionDays={}, systemRetentionDays={})",
                        namespace,
                        flowId,
                        purgeProperties.effectiveCron(),
                        purgeProperties.effectiveRetentionDays(),
                        purgeProperties.effectiveSystemRetentionDays());
            } else {
                kestraClient.deleteFlow(namespace, flowId);
                synced.set(true);
                log.info("已停用并清理 Kestra 自动 Purge 维护流: {}/{}", namespace, flowId);
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("同步 Kestra 自动 Purge 维护流失败，将在后续周期自动重试: {}/{}, error={}",
                    namespace, flowId, ex.getMessage());
            return false;
        }
    }

    boolean isSynced() {
        return synced.get();
    }

    private boolean hasKestraCredentials() {
        return hasText(kestraProperties.getBaseUrl())
                && hasText(kestraProperties.getUsername())
                && hasText(kestraProperties.getPassword());
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}

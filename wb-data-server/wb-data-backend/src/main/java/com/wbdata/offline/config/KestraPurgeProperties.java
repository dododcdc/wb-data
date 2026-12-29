package com.wbdata.offline.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Kestra 历史执行与存储自动清理（Purge）配置。
 * 由后端自动幂等同步至 Kestra 的 system 命名空间定时维护任务，防止 PostgreSQL 与 /app/storage 无限膨胀。
 */
@Component
@ConfigurationProperties(prefix = "wbdata.offline.kestra.purge")
public class KestraPurgeProperties {

    public static final String DEFAULT_NAMESPACE = "system";
    public static final String DEFAULT_FLOW_ID = "wb-data-kestra-purge";
    public static final String DEFAULT_CRON = "50 3 * * *";
    public static final int DEFAULT_RETENTION_DAYS = 90;
    public static final int DEFAULT_SYSTEM_RETENTION_DAYS = 14;
    public static final int DEFAULT_BATCH_SIZE = 100;

    private boolean enabled = true;
    private String namespace = DEFAULT_NAMESPACE;
    private String flowId = DEFAULT_FLOW_ID;
    private String cron = DEFAULT_CRON;
    private int retentionDays = DEFAULT_RETENTION_DAYS;
    private int systemRetentionDays = DEFAULT_SYSTEM_RETENTION_DAYS;
    private int batchSize = DEFAULT_BATCH_SIZE;
    private long syncInitialDelayMs = 15_000L;
    private long syncRetryDelayMs = 300_000L;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public String getFlowId() {
        return flowId;
    }

    public void setFlowId(String flowId) {
        this.flowId = flowId;
    }

    public String getCron() {
        return cron;
    }

    public void setCron(String cron) {
        this.cron = cron;
    }

    public int getRetentionDays() {
        return retentionDays;
    }

    public void setRetentionDays(int retentionDays) {
        this.retentionDays = retentionDays;
    }

    public int getSystemRetentionDays() {
        return systemRetentionDays;
    }

    public void setSystemRetentionDays(int systemRetentionDays) {
        this.systemRetentionDays = systemRetentionDays;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public long getSyncInitialDelayMs() {
        return syncInitialDelayMs;
    }

    public void setSyncInitialDelayMs(long syncInitialDelayMs) {
        this.syncInitialDelayMs = syncInitialDelayMs;
    }

    public long getSyncRetryDelayMs() {
        return syncRetryDelayMs;
    }

    public void setSyncRetryDelayMs(long syncRetryDelayMs) {
        this.syncRetryDelayMs = syncRetryDelayMs;
    }

    public String effectiveNamespace() {
        return (namespace == null || namespace.isBlank()) ? DEFAULT_NAMESPACE : namespace.trim();
    }

    public String effectiveFlowId() {
        return (flowId == null || flowId.isBlank()) ? DEFAULT_FLOW_ID : flowId.trim();
    }

    public String effectiveCron() {
        return (cron == null || cron.isBlank()) ? DEFAULT_CRON : cron.trim();
    }

    public int effectiveRetentionDays() {
        return Math.max(retentionDays, 1);
    }

    public int effectiveSystemRetentionDays() {
        return Math.max(systemRetentionDays, 1);
    }

    public int effectiveBatchSize() {
        return Math.min(Math.max(batchSize, 1), 1000);
    }
}

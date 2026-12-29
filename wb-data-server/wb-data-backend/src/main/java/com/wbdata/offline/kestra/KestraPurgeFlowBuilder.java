package com.wbdata.offline.kestra;

import com.wbdata.offline.config.KestraPurgeProperties;

import java.util.regex.Pattern;

/**
 * 构建 Kestra 官方 PurgeExecutions + PurgeLogs 定时清理维护流 YAML。
 * <p>
 * 默认采用两级窗口：
 * 1) 对高频 Git 同步所在的 {@code system} 命名空间采用更短保留期（默认 14 天）；
 * 2) 对全租户所有命名空间（含运维任务 {@code g*-*} 与调试执行 {@code wb-debug-*}）采用全局保留期（默认 90 天）。
 */
public final class KestraPurgeFlowBuilder {

    private static final Pattern KESTRA_IDENTIFIER = Pattern.compile("^[A-Za-z0-9._-]{1,150}$");
    private static final Pattern SAFE_CRON_TOKEN = Pattern.compile("^[0-9A-Za-z*/?,#-]+$");

    private KestraPurgeFlowBuilder() {
    }

    public static String build(KestraPurgeProperties properties) {
        String namespace = properties.effectiveNamespace();
        String flowId = properties.effectiveFlowId();
        String cron = properties.effectiveCron();
        int retentionDays = properties.effectiveRetentionDays();
        int systemRetentionDays = properties.effectiveSystemRetentionDays();
        int batchSize = properties.effectiveBatchSize();

        validateIdentifier(namespace, "namespace");
        validateIdentifier(flowId, "flowId");
        validateCron(cron);

        StringBuilder yaml = new StringBuilder();
        yaml.append("id: ").append(flowId).append('\n');
        yaml.append("namespace: ").append(namespace).append('\n');
        yaml.append("description: \"Automated retention purge managed by wb-data (global=")
                .append(retentionDays).append("d, system=")
                .append(Math.min(systemRetentionDays, retentionDays)).append("d)\"\n");
        yaml.append("""
                concurrency:
                  limit: 1
                  behavior: CANCEL
                triggers:
                  - id: schedule
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "%s"
                tasks:
                """.formatted(cron));

        if (systemRetentionDays < retentionDays) {
            yaml.append("""
                      - id: purge_system_executions
                        type: io.kestra.plugin.core.execution.PurgeExecutions
                        namespace: %s
                        endDate: "{{ now() | dateAdd(-%d, 'DAYS') }}"
                        states:
                          - SUCCESS
                          - WARNING
                          - FAILED
                          - KILLED
                          - CANCELLED
                        purgeExecution: true
                        purgeLog: false
                        purgeMetric: true
                        purgeStorage: true
                        batchSize: %d
                      - id: purge_system_logs
                        type: io.kestra.plugin.core.log.PurgeLogs
                        namespace: %s
                        endDate: "{{ now() | dateAdd(-%d, 'DAYS') }}"
                    """.formatted(namespace, systemRetentionDays, batchSize, namespace, systemRetentionDays));
        }

        yaml.append("""
                  - id: purge_all_executions
                    type: io.kestra.plugin.core.execution.PurgeExecutions
                    endDate: "{{ now() | dateAdd(-%d, 'DAYS') }}"
                    states:
                      - SUCCESS
                      - WARNING
                      - FAILED
                      - KILLED
                      - CANCELLED
                    purgeExecution: true
                    purgeLog: false
                    purgeMetric: true
                    purgeStorage: true
                    batchSize: %d
                  - id: purge_all_logs
                    type: io.kestra.plugin.core.log.PurgeLogs
                    endDate: "{{ now() | dateAdd(-%d, 'DAYS') }}"
                """.formatted(retentionDays, batchSize, retentionDays));

        return yaml.toString();
    }

    private static void validateIdentifier(String value, String fieldName) {
        if (value == null || !KESTRA_IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("无效的 Kestra purge " + fieldName + ": " + value);
        }
    }

    private static void validateCron(String cron) {
        if (cron == null || cron.isBlank()) {
            throw new IllegalArgumentException("Kestra purge cron 不能为空");
        }
        String[] parts = cron.trim().split("\\s+");
        if (parts.length != 5) {
            throw new IllegalArgumentException("Kestra purge cron 须为 5 段标准 Unix 表达式: " + cron);
        }
        for (String part : parts) {
            if (!SAFE_CRON_TOKEN.matcher(part).matches()) {
                throw new IllegalArgumentException("Kestra purge cron 包含非法字符: " + cron);
            }
        }
    }
}

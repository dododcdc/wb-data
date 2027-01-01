package com.wbdata.quality.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.enums.AlertDeliveryStatus;
import com.wbdata.alert.enums.AlertEventType;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.sender.AlertMessage;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertSendResult;
import com.wbdata.alert.sender.AlertWebhookSender;
import com.wbdata.alert.service.AlertChannelService;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.group.entity.WbProjectGroup;
import com.wbdata.group.mapper.WbProjectGroupMapper;
import com.wbdata.offline.mapper.WbOfflineFlowIndexMapper;
import com.wbdata.offline.transfer.config.TransferInternalProperties;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.QueryRequest;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.quality.dto.QualityCheckLogListResponse;
import com.wbdata.quality.dto.QualityCheckRunResponse;
import com.wbdata.quality.dto.QualityExecuteRequest;
import com.wbdata.quality.dto.QualityNodeConfig;
import com.wbdata.quality.dto.QualityRuleConfig;
import com.wbdata.quality.dto.QualityRuleResult;
import com.wbdata.quality.dto.QualitySeverity;
import com.wbdata.quality.dto.QualityTestRunRequest;
import com.wbdata.quality.entity.WbQualityCheckLog;
import com.wbdata.quality.mapper.WbQualityCheckLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class QualityExecutionService {

    static final int DEFAULT_TIMEOUT_SECONDS = 60;
    static final int MIN_TIMEOUT_SECONDS = 5;
    static final int MAX_TIMEOUT_SECONDS = 300;
    static final int MAX_RULES_PER_NODE = 30;
    static final int SCALAR_ROW_LIMIT = 2;

    private static final TypeReference<List<QualityRuleResult>> RESULT_LIST_TYPE = new TypeReference<>() {
    };

    private final DataSourceService dataSourceService;
    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;
    private final TransferInternalProperties internalProperties;
    private final WbQualityCheckLogMapper checkLogMapper;
    private final AlertChannelService alertChannelService;
    private final AlertWebhookSender alertWebhookSender;
    private final WbAlertDeliveryLogMapper alertDeliveryLogMapper;
    private final AlertProperties alertProperties;
    private final WbProjectGroupMapper projectGroupMapper;
    private final ObjectMapper objectMapper;

    public record InternalExecutionOutcome(
            QualityCheckRunResponse summary,
            String logOutput,
            boolean blocked
    ) {
    }

    public QualityCheckRunResponse testRun(Long groupId, QualityTestRunRequest request) {
        if (request == null || request.dataSourceId() == null || request.config() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择数据源并配置至少一条校验规则");
        }
        DataSource ds = requireGroupDataSource(groupId, request.dataSourceId());
        return runRules(groupId, null, "test-run", "quality_check", ds, request.config(), request.parameters(), false);
    }

    public InternalExecutionOutcome executeFromKestra(String providedToken, QualityExecuteRequest request) {
        validateInternalToken(providedToken);
        if (request == null || request.groupId() == null || request.dataSourceId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据质量校验执行请求缺少必要参数");
        }
        QualityNodeConfig config = resolveConfig(request);
        DataSource ds = requireGroupDataSource(request.groupId(), request.dataSourceId());
        String flowId = isBlank(request.flowId()) ? "unknown-flow" : request.flowId().trim();
        String taskId = isBlank(request.taskId()) ? "quality_check" : request.taskId().trim();
        String executionId = isBlank(request.executionId()) ? null : request.executionId().trim();

        boolean debugRun = !isBlank(request.namespace()) && request.namespace().trim().startsWith("wb-debug-");
        QualityCheckRunResponse summary = runRules(
                request.groupId(), executionId, flowId, taskId, ds, config, request.parameters(), !debugRun);
        String logOutput = formatLogOutput(summary, debugRun);
        boolean blocked = WbQualityCheckLog.STATUS_BLOCKED.equals(summary.overallStatus())
                || WbQualityCheckLog.STATUS_ERROR.equals(summary.overallStatus());
        return new InternalExecutionOutcome(summary, logOutput, blocked);
    }

    private QualityNodeConfig resolveConfig(QualityExecuteRequest request) {
        if (!isBlank(request.configBase64())) {
            try {
                byte[] decoded = Base64.getMimeDecoder().decode(request.configBase64().trim());
                return QualitySqlBuilder.parseStrictConfig(new String(decoded, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据质量校验配置 Base64 解码失败");
            }
        }
        if (request.config() != null) {
            return request.config();
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据质量校验执行请求缺少规则配置");
    }

    public List<QualityCheckRunResponse> listByExecution(Long groupId, String executionId) {
        if (isBlank(executionId)) {
            return List.of();
        }
        return checkLogMapper.findByGroupAndExecution(groupId, executionId.trim()).stream()
                .map(this::toResponse)
                .toList();
    }

    public List<QualityCheckRunResponse> listRecentByTable(Long groupId,
                                                           Long dataSourceId,
                                                           @Nullable String database,
                                                           String table,
                                                           int limit) {
        if (groupId == null || dataSourceId == null || isBlank(table)) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return checkLogMapper.findRecentByTable(groupId, dataSourceId, database == null ? "" : database.trim(), table.trim(), safeLimit)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    public QualityCheckLogListResponse listLogs(Long groupId,
                                                @Nullable String status,
                                                @Nullable String keyword,
                                                @Nullable Integer page,
                                                @Nullable Integer pageSize) {
        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
        String normalizedStatus = isBlank(status) ? null : status.trim().toUpperCase(Locale.ROOT);
        String keywordLike = isBlank(keyword) ? null : "%" + WbOfflineFlowIndexMapper.escapeLikeValue(keyword.trim()) + "%";

        long total = checkLogMapper.countFiltered(groupId, normalizedStatus, keywordLike);
        int offset = (safePage - 1) * safeSize;
        List<WbQualityCheckLog> rows = total == 0 || offset >= total
                ? List.of()
                : checkLogMapper.findFilteredPage(groupId, normalizedStatus, keywordLike, safeSize, offset);
        return new QualityCheckLogListResponse(
                rows.stream().map(this::toResponse).toList(),
                total,
                safePage,
                safeSize
        );
    }

    private QualityCheckRunResponse runRules(Long groupId,
                                             @Nullable String executionId,
                                             String flowId,
                                             String taskId,
                                             DataSource ds,
                                             QualityNodeConfig config,
                                             @Nullable Map<String, String> parameters,
                                             boolean persistAndAlert) {
        List<QualityRuleConfig> enabledRules = config.rules() == null
                ? List.of()
                : config.rules().stream().filter(r -> r != null && r.isEnabled()).toList();
        if (enabledRules.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请至少启用一条数据质量校验规则");
        }
        if (enabledRules.size() > MAX_RULES_PER_NODE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "单个质量校验节点最多支持 " + MAX_RULES_PER_NODE + " 条规则");
        }

        DataSourcePlugin plugin = pluginRegistry.getPlugin(ds.getType())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的数据源类型: " + ds.getType()));
        int timeoutSeconds = resolveTimeoutSeconds(config.timeoutSeconds());
        String database = isBlank(config.database()) ? null : config.database().trim();
        String renderedWhere = isBlank(config.whereClause())
                ? null
                : QualitySqlBuilder.renderParameters(config.whereClause(), parameters, ds.getType()).trim();

        long batchStartNs = System.nanoTime();
        List<QualityRuleResult> results = new ArrayList<>(enabledRules.size());
        int passed = 0;
        int warned = 0;
        int blocked = 0;

        for (int i = 0; i < enabledRules.size(); i++) {
            QualityRuleConfig rule = enabledRules.get(i);
            String ruleId = isBlank(rule.id()) ? "rule-" + (i + 1) : rule.id().trim();
            String ruleName = isBlank(rule.name()) ? ("规则 " + (i + 1)) : rule.name().trim();
            QualitySeverity severity = QualitySeverity.parse(rule.severity());
            if (severity == null) {
                severity = QualitySeverity.BLOCK;
            }
            long ruleStartNs = System.nanoTime();
            String executedSql = "";
            String expectedText = "";
            try {
                QualitySqlBuilder.BuiltRule built = QualitySqlBuilder.buildRuleSql(config, rule, ds.getType(), parameters);
                executedSql = built.sql();
                expectedText = built.expectedText();

                QueryRequest queryRequest = new QueryRequest(
                        connectionInfoFactory.pooled(ds, database),
                        executedSql,
                        SCALAR_ROW_LIMIT,
                        timeoutSeconds,
                        true
                );
                QueryResult qr = plugin.executeQuery(queryRequest);
                BigDecimal rawMetric = QualitySqlBuilder.extractScalarMetric(qr);
                BigDecimal displayMetric = QualitySqlBuilder.normalizeDisplayNumber(rawMetric, built.ruleType());
                boolean ok = QualitySqlBuilder.evaluateCondition(rawMetric, built.ruleType(), built.operator(), rule);

                long elapsedMs = Math.max(0L, (System.nanoTime() - ruleStartNs) / 1_000_000L);
                if (ok) {
                    passed++;
                    results.add(new QualityRuleResult(
                            ruleId, ruleName, built.ruleType().name(), severity.name(),
                            "PASSED", displayMetric, expectedText, executedSql, elapsedMs, null
                    ));
                } else if (severity == QualitySeverity.WARN) {
                    warned++;
                    results.add(new QualityRuleResult(
                            ruleId, ruleName, built.ruleType().name(), severity.name(),
                            "WARNED", displayMetric, expectedText, executedSql, elapsedMs,
                            "实际值 " + displayMetric.toPlainString() + " 不满足期望条件 " + expectedText
                    ));
                } else {
                    blocked++;
                    results.add(new QualityRuleResult(
                            ruleId, ruleName, built.ruleType().name(), severity.name(),
                            "BLOCKED", displayMetric, expectedText, executedSql, elapsedMs,
                            "实际值 " + displayMetric.toPlainString() + " 不满足期望条件 " + expectedText
                    ));
                }
            } catch (RuntimeException ex) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - ruleStartNs) / 1_000_000L);
                String errMsg = ex instanceof ResponseStatusException rse && rse.getReason() != null
                        ? rse.getReason()
                        : (ex.getMessage() == null ? "校验执行失败" : ex.getMessage());
                if (severity == QualitySeverity.WARN && !(ex instanceof ResponseStatusException)) {
                    warned++;
                    results.add(new QualityRuleResult(
                            ruleId, ruleName, rule.type(), severity.name(),
                            "ERROR", null, expectedText, executedSql, elapsedMs, errMsg
                    ));
                } else {
                    blocked++;
                    results.add(new QualityRuleResult(
                            ruleId, ruleName, rule.type(), severity.name(),
                            "ERROR", null, expectedText, executedSql, elapsedMs, errMsg
                    ));
                }
            }
        }

        long totalDurationMs = Math.max(0L, (System.nanoTime() - batchStartNs) / 1_000_000L);
        String overallStatus;
        if (blocked > 0) {
            overallStatus = WbQualityCheckLog.STATUS_BLOCKED;
        } else if (warned > 0) {
            overallStatus = WbQualityCheckLog.STATUS_WARNED;
        } else {
            overallStatus = WbQualityCheckLog.STATUS_PASSED;
        }

        boolean alertSent = false;
        if (persistAndAlert && warned > 0 && config.alertChannelIds() != null && !config.alertChannelIds().isEmpty()) {
            alertSent = dispatchWeakRuleAlert(groupId, executionId, flowId, taskId, ds, config, renderedWhere, results);
        }

        LocalDateTime now = LocalDateTime.now();
        Long persistedId = null;
        if (persistAndAlert) {
            WbQualityCheckLog entity = new WbQualityCheckLog();
            entity.setGroupId(groupId);
            entity.setExecutionId(executionId);
            entity.setFlowId(flowId);
            entity.setTaskId(taskId);
            entity.setDatasourceId(ds.getId());
            entity.setDatasourceName(ds.getName());
            entity.setTargetDatabase(database);
            entity.setTargetTable(isBlank(config.table()) ? null : config.table().trim());
            entity.setWhereClause(renderedWhere);
            entity.setOverallStatus(overallStatus);
            entity.setTotalRules(enabledRules.size());
            entity.setPassedRules(passed);
            entity.setWarnedRules(warned);
            entity.setBlockedRules(blocked);
            entity.setAlertSent(alertSent);
            entity.setResultsJson(writeResultsJson(results));
            entity.setDurationMs(totalDurationMs);
            entity.setCreatedAt(now);
            checkLogMapper.insert(entity);
            persistedId = entity.getId();
        }

        return new QualityCheckRunResponse(
                persistedId,
                executionId,
                flowId,
                taskId,
                ds.getId(),
                ds.getName(),
                database,
                isBlank(config.table()) ? null : config.table().trim(),
                renderedWhere,
                overallStatus,
                enabledRules.size(),
                passed,
                warned,
                blocked,
                alertSent,
                totalDurationMs,
                now,
                results
        );
    }

    private boolean dispatchWeakRuleAlert(Long groupId,
                                          @Nullable String executionId,
                                          String flowId,
                                          String taskId,
                                          DataSource ds,
                                          QualityNodeConfig config,
                                          @Nullable String renderedWhere,
                                          List<QualityRuleResult> results) {
        Map<Long, WbAlertChannel> channelMap = alertChannelService.findChannelMapByGroup(groupId);
        if (channelMap.isEmpty()) {
            return false;
        }
        WbProjectGroup group = projectGroupMapper.selectById(groupId);
        String groupName = group != null && !isBlank(group.getName()) ? group.getName() : ("Group #" + groupId);
        List<QualityRuleResult> warnFailures = results.stream()
                .filter(r -> "WARNED".equals(r.status()) || ("ERROR".equals(r.status()) && "WARN".equals(r.severity())))
                .toList();
        if (warnFailures.isEmpty()) {
            return false;
        }

        StringBuilder reason = new StringBuilder();
        reason.append("数据质量节点「").append(taskId).append("」（数据源 ").append(ds.getName());
        if (!isBlank(config.table())) {
            reason.append(" / ").append(isBlank(config.database()) ? config.table() : config.database() + "." + config.table());
        }
        reason.append("）存在 ").append(warnFailures.size()).append(" 条弱规则未通过");
        if (!isBlank(renderedWhere)) {
            reason.append("，过滤条件：").append(renderedWhere);
        }
        reason.append("：");
        for (int i = 0; i < Math.min(warnFailures.size(), 5); i++) {
            QualityRuleResult r = warnFailures.get(i);
            reason.append(" [").append(r.ruleName()).append(": ")
                    .append(r.errorMessage() != null ? r.errorMessage() : r.status()).append("]");
        }

        String detailUrl = buildExecutionDetailUrl(executionId);
        AlertMessage message = new AlertMessage(
                AlertEventType.QUALITY_WARN,
                "【WB Data 告警】数据质量校验未通过",
                "弱规则校验未通过（已放行下游）",
                groupName,
                null,
                flowId,
                null,
                flowId,
                executionId,
                null,
                false,
                detailUrl,
                reason.toString(),
                null,
                Instant.now()
        );

        boolean anySent = false;
        LocalDateTime now = LocalDateTime.now();
        for (Long channelId : config.alertChannelIds().stream().distinct().toList()) {
            WbAlertChannel entity = channelMap.get(channelId);
            if (entity == null || !Boolean.TRUE.equals(entity.getEnabled())) {
                continue;
            }
            try {
                AlertChannelService.DecryptedChannel decrypted = alertChannelService.decryptChannel(entity);
                AlertPayloadFormatter.PreparedRequest prepared = alertWebhookSender.prepare(
                        decrypted.channelType(), decrypted.endpointUrl(), decrypted.secret(), message);
                AlertSendResult sendResult = alertWebhookSender.send(decrypted.channelType(), prepared);

                WbAlertDeliveryLog logEntry = new WbAlertDeliveryLog();
                logEntry.setGroupId(groupId);
                logEntry.setRuleId(null);
                logEntry.setRuleNameSnapshot("数据质量节点：" + taskId);
                logEntry.setChannelId(decrypted.id());
                logEntry.setChannelNameSnapshot(decrypted.name());
                logEntry.setChannelType(decrypted.channelType().name());
                logEntry.setEventType(AlertEventType.QUALITY_WARN.name());
                logEntry.setFlowId(flowId);
                logEntry.setExecutionId(executionId);
                logEntry.setDedupKey("dq:" + groupId + ":" + flowId + ":" + taskId + ":" + channelId + ":" + UUID.randomUUID());
                logEntry.setStatus(sendResult.success() ? AlertDeliveryStatus.SUCCESS.name() : AlertDeliveryStatus.FAILED.name());
                logEntry.setRetryCount(0);
                logEntry.setHttpStatus(sendResult.httpStatus());
                logEntry.setErrorMessage(sendResult.errorMessage());
                logEntry.setPayloadSummary(prepared.payloadSummary());
                logEntry.setTriggeredAt(now);
                logEntry.setSentAt(LocalDateTime.now());
                logEntry.setCreatedAt(now);
                alertDeliveryLogMapper.insert(logEntry);
                if (sendResult.success()) {
                    anySent = true;
                }
            } catch (RuntimeException ex) {
                log.warn("发送数据质量弱规则告警失败 groupId={}, channelId={}, flowId={}: {}",
                        groupId, channelId, flowId, ex.getMessage());
            }
        }
        return anySent;
    }

    @Nullable
    private String buildExecutionDetailUrl(@Nullable String executionId) {
        if (isBlank(executionId) || alertProperties == null || isBlank(alertProperties.getPublicBaseUrl())) {
            return null;
        }
        String base = alertProperties.getPublicBaseUrl().trim();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/operations/instances?execution=" + URLEncoder.encode(executionId, StandardCharsets.UTF_8);
    }

    private String formatLogOutput(QualityCheckRunResponse summary, boolean debugRun) {
        StringBuilder sb = new StringBuilder();
        sb.append("========== WB-Data 数据质量校验报告 ==========\n");
        sb.append("任务: ").append(summary.flowId()).append(" / 节点: ").append(summary.taskId()).append('\n');
        sb.append("数据源: ").append(summary.dataSourceName());
        if (!isBlank(summary.table())) {
            sb.append(" | 目标表: ").append(isBlank(summary.database()) ? summary.table() : summary.database() + "." + summary.table());
        }
        sb.append('\n');
        if (!isBlank(summary.whereClause())) {
            sb.append("过滤条件: ").append(summary.whereClause()).append('\n');
        }
        sb.append("总览: ").append(summary.overallStatus())
                .append("（通过 ").append(summary.passedRules())
                .append(" / 告警 ").append(summary.warnedRules())
                .append(" / 阻断 ").append(summary.blockedRules())
                .append(" / 共 ").append(summary.totalRules()).append(" 条，耗时 ")
                .append(summary.durationMs()).append(" ms）\n");
        for (QualityRuleResult r : summary.results()) {
            sb.append(" - [").append(r.status()).append("][")
                    .append("BLOCK".equals(r.severity()) ? "强规则" : "弱规则").append("] ")
                    .append(r.ruleName())
                    .append(" | 实际值=").append(r.actualValue() == null ? "N/A" : r.actualValue().toPlainString())
                    .append(" | 期望=").append(isBlank(r.expectedText()) ? "-" : r.expectedText())
                    .append(" (").append(r.durationMs()).append("ms)");
            if (!isBlank(r.errorMessage())) {
                sb.append(" => ").append(r.errorMessage());
            }
            sb.append('\n');
        }
        if (debugRun) {
            sb.append("（画布调试执行：不推送真实告警，不写入运维中心正式质量记录）\n");
        } else if (summary.alertSent()) {
            sb.append("弱规则告警已推送至配置的通知渠道。\n");
        }
        sb.append("==============================================\n");
        return sb.toString();
    }

    private void validateInternalToken(@Nullable String providedToken) {
        String configuredToken = internalProperties.getInternalToken();
        if (configuredToken == null || configuredToken.isBlank() || providedToken == null
                || !MessageDigest.isEqual(configuredToken.getBytes(StandardCharsets.UTF_8),
                providedToken.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Internal token is invalid");
        }
    }

    private DataSource requireGroupDataSource(Long groupId, Long dataSourceId) {
        DataSource ds = dataSourceService.getById(dataSourceId);
        if (ds == null || !groupId.equals(ds.getGroupId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "目标数据源不存在或不属于当前项目组");
        }
        return ds;
    }

    private static int resolveTimeoutSeconds(@Nullable Integer raw) {
        if (raw == null) {
            return DEFAULT_TIMEOUT_SECONDS;
        }
        return Math.max(MIN_TIMEOUT_SECONDS, Math.min(MAX_TIMEOUT_SECONDS, raw));
    }

    private String writeResultsJson(List<QualityRuleResult> results) {
        try {
            return objectMapper.writeValueAsString(results);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private List<QualityRuleResult> readResultsJson(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, RESULT_LIST_TYPE);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private QualityCheckRunResponse toResponse(WbQualityCheckLog row) {
        return new QualityCheckRunResponse(
                row.getId(),
                row.getExecutionId(),
                row.getFlowId(),
                row.getTaskId(),
                row.getDatasourceId(),
                row.getDatasourceName(),
                row.getTargetDatabase(),
                row.getTargetTable(),
                row.getWhereClause(),
                row.getOverallStatus(),
                row.getTotalRules() == null ? 0 : row.getTotalRules(),
                row.getPassedRules() == null ? 0 : row.getPassedRules(),
                row.getWarnedRules() == null ? 0 : row.getWarnedRules(),
                row.getBlockedRules() == null ? 0 : row.getBlockedRules(),
                Boolean.TRUE.equals(row.getAlertSent()),
                row.getDurationMs() == null ? 0L : row.getDurationMs(),
                row.getCreatedAt(),
                readResultsJson(row.getResultsJson())
        );
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }
}

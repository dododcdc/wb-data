package com.wbdata.offline.service;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从离线任务的 flow.yaml 与 .transfer.json 内容中轻量提取所引用的数据源 ID 与传输配置路径。
 */
public final class OfflineDataSourceRefParser {

    private static final Pattern META_DATASOURCE_ID = Pattern.compile("\\bdataSourceId=(\\d+)");
    private static final Pattern YAML_DATASOURCE_ID = Pattern.compile("(?m)^\\s*dataSourceId\\s*:\\s*[\"']?(\\d+)[\"']?\\s*$");
    private static final Pattern META_TRANSFER_CONFIG_PATH = Pattern.compile("\\btransferConfigPath=([^\\s;\\r\\n]+)");
    private static final Pattern JSON_DATASOURCE_ID = Pattern.compile("\"dataSourceId\"\\s*:\\s*\"?(\\d+)\"?");

    private OfflineDataSourceRefParser() {
    }

    public static Set<Long> extractDataSourceIdsFromFlowYaml(String yamlContent) {
        if (yamlContent == null || yamlContent.isBlank()) {
            return Set.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        collectPositiveLongMatches(META_DATASOURCE_ID.matcher(yamlContent), ids);
        collectPositiveLongMatches(YAML_DATASOURCE_ID.matcher(yamlContent), ids);
        return Collections.unmodifiableSet(ids);
    }

    public static Set<String> extractTransferConfigPathsFromFlowYaml(String yamlContent) {
        if (yamlContent == null || yamlContent.isBlank()) {
            return Set.of();
        }
        Set<String> paths = new LinkedHashSet<>();
        Matcher matcher = META_TRANSFER_CONFIG_PATH.matcher(yamlContent);
        while (matcher.find()) {
            String raw = matcher.group(1);
            if (raw != null && !raw.isBlank()) {
                String normalized = raw.trim().replace('\\', '/');
                while (normalized.startsWith("./")) {
                    normalized = normalized.substring(2);
                }
                if (!normalized.isBlank()) {
                    paths.add(normalized);
                }
            }
        }
        return Collections.unmodifiableSet(paths);
    }

    public static Set<Long> extractDataSourceIdsFromTransferJson(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return Set.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        collectPositiveLongMatches(JSON_DATASOURCE_ID.matcher(jsonContent), ids);
        return Collections.unmodifiableSet(ids);
    }

    private static void collectPositiveLongMatches(Matcher matcher, Set<Long> target) {
        while (matcher.find()) {
            String raw = matcher.group(1);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            try {
                long value = Long.parseLong(raw);
                if (value > 0) {
                    target.add(value);
                }
            } catch (NumberFormatException ignored) {
                // Ignore overflowed numeric tokens.
            }
        }
    }
}

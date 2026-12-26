package com.wbdata.offline.service;

import org.springframework.lang.Nullable;

import java.util.List;

/**
 * 离线编排域面向数据质量域的解耦端口，避免 {@code offline -> quality} 反向包依赖形成域循环。
 */
public interface OfflineQualityConfigPort {

    void validateStaticConfig(String scriptJson, @Nullable String dataSourceType);

    List<String> extractParameterKeys(String scriptJson);
}

package com.wbdata.quality.service;

import com.wbdata.offline.service.OfflineQualityConfigPort;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 将数据质量校验的静态规则校验与参数提取能力适配给离线编排域。
 */
@Component
public class QualityConfigPortAdapter implements OfflineQualityConfigPort {

    @Override
    public void validateStaticConfig(String scriptJson, @Nullable String dataSourceType) {
        QualitySqlBuilder.validateStaticConfig(scriptJson, dataSourceType);
    }

    @Override
    public List<String> extractParameterKeys(String scriptJson) {
        return QualitySqlBuilder.extractParameterKeys(QualitySqlBuilder.parseStrictConfig(scriptJson));
    }
}

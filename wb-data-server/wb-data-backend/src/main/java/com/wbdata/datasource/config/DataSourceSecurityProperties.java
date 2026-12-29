package com.wbdata.datasource.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "wbdata.datasource")
public class DataSourceSecurityProperties {

    /**
     * 是否允许数据源指向本机环回或 WB-Data 自身基础设施（元数据库、Kestra 等）。
     * 仅限本地 dev 环境开启；生产默认 false。
     */
    private boolean allowInternalInfra = false;

    /**
     * 生产环境下默认禁止作为业务数据源连接的主机名黑名单（不区分大小写）。
     */
    private List<String> blockedHosts = new ArrayList<>(List.of(
            "mysql",
            "kestra-postgres",
            "kestra",
            "backend",
            "nginx"
    ));
}

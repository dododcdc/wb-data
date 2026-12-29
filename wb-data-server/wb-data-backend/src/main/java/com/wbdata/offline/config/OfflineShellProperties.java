package com.wbdata.offline.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 离线开发 Shell 节点沙箱配置（统一归口 {@code wbdata.offline.shell.*}）。
 */
@Component
@ConfigurationProperties(prefix = "wbdata.offline.shell")
public class OfflineShellProperties {

    /**
     * 默认官方基础镜像：同时包含 bash、curl 与 GNU coreutils（支持参数化 Shell 的 base64 -w 0 与回调渲染）。
     */
    public static final String DEFAULT_IMAGE = "buildpack-deps:jammy-curl";
    public static final String DEFAULT_MEMORY_LIMIT = "512Mb";
    public static final double DEFAULT_CPU_LIMIT = 1.0;

    private boolean enabled = true;
    private String image = DEFAULT_IMAGE;
    private String memoryLimit = DEFAULT_MEMORY_LIMIT;
    private Double cpuLimit = DEFAULT_CPU_LIMIT;
    private String networkMode = "";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getImage() {
        return image == null || image.isBlank() ? DEFAULT_IMAGE : image.trim();
    }

    public void setImage(String image) {
        this.image = image;
    }

    public String getMemoryLimit() {
        return memoryLimit == null ? "" : memoryLimit.trim();
    }

    public void setMemoryLimit(String memoryLimit) {
        this.memoryLimit = memoryLimit;
    }

    @Nullable
    public Double getCpuLimit() {
        return cpuLimit;
    }

    public void setCpuLimit(@Nullable Double cpuLimit) {
        this.cpuLimit = cpuLimit;
    }

    public String getNetworkMode() {
        return networkMode == null ? "" : networkMode.trim();
    }

    public void setNetworkMode(String networkMode) {
        this.networkMode = networkMode;
    }
}

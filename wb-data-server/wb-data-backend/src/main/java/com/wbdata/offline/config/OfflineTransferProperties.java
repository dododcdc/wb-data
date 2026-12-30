package com.wbdata.offline.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "wbdata.offline.transfer")
public class OfflineTransferProperties implements EnvironmentAware, InitializingBean {
    public static final String DEFAULT_SEATUNNEL_IMAGE = "wb-data-seatunnel:2.3.13";
    public static final String DEFAULT_SEATUNNEL_HOME = "/opt/seatunnel";
    public static final String DEFAULT_HIVE_SQL_IMAGE = "apache/hive:4.0.0";
    public static final String DEFAULT_DOCKER_MEMORY_LIMIT = "2Gb";
    public static final double DEFAULT_DOCKER_CPU_LIMIT = 2.0;

    private TransferRunner runner = TransferRunner.DOCKER;
    private TransferDeployMode seatunnelDeployMode = TransferDeployMode.LOCAL;
    private String seatunnelImage = DEFAULT_SEATUNNEL_IMAGE;
    private String seatunnelHome = DEFAULT_SEATUNNEL_HOME;
    private String hiveSqlImage = DEFAULT_HIVE_SQL_IMAGE;
    private String dockerNetwork = "wb-data_default";
    private String dockerMemoryLimit = DEFAULT_DOCKER_MEMORY_LIMIT;
    private Double dockerCpuLimit = DEFAULT_DOCKER_CPU_LIMIT;
    private String internalBaseUrlEnv = "WB_DATA_INTERNAL_BASE_URL";
    private String internalTokenEnv = "WB_DATA_INTERNAL_TOKEN";
    private String internalBaseUrl;
    private String internalToken;
    private String containerHostRewrite = "";
    private List<String> dockerVolumes = new ArrayList<>();
    @Nullable
    private transient Environment environment;
    private transient OfflineTransferBaseUrlResolver baseUrlResolver = new OfflineTransferBaseUrlResolver();
    private transient boolean autoDeriveInDev;
    @Nullable
    private transient String derivedInternalBaseUrl;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    void setBaseUrlResolver(OfflineTransferBaseUrlResolver baseUrlResolver) {
        this.baseUrlResolver = baseUrlResolver;
    }

    @Override
    public void afterPropertiesSet() {
        autoDeriveInDev = OfflineTransferBaseUrlResolver.isPureDevProfile(environment)
                && (internalBaseUrl == null || internalBaseUrl.isBlank());
        if (autoDeriveInDev && environment != null) {
            derivedInternalBaseUrl = baseUrlResolver.resolveAutoDerived(environment);
        } else if (environment != null) {
            internalBaseUrl = baseUrlResolver.resolve(this, environment);
        }
    }

    public String getContainerHostRewrite() {
        return containerHostRewrite;
    }

    public void setContainerHostRewrite(String containerHostRewrite) {
        this.containerHostRewrite = containerHostRewrite == null ? "" : containerHostRewrite;
    }

    public TransferRunner getRunner() {
        return runner == null ? TransferRunner.DOCKER : runner;
    }

    public void setRunner(TransferRunner runner) {
        this.runner = runner == null ? TransferRunner.DOCKER : runner;
    }

    public TransferDeployMode getSeatunnelDeployMode() {
        return seatunnelDeployMode == null ? TransferDeployMode.LOCAL : seatunnelDeployMode;
    }

    public void setSeatunnelDeployMode(TransferDeployMode seatunnelDeployMode) {
        this.seatunnelDeployMode = seatunnelDeployMode == null ? TransferDeployMode.LOCAL : seatunnelDeployMode;
    }

    public String getSeatunnelHome() {
        return seatunnelHome == null || seatunnelHome.isBlank() ? DEFAULT_SEATUNNEL_HOME : seatunnelHome;
    }

    public void setSeatunnelHome(String seatunnelHome) {
        this.seatunnelHome = seatunnelHome == null || seatunnelHome.isBlank()
                ? DEFAULT_SEATUNNEL_HOME
                : seatunnelHome;
    }

    public String getSeatunnelImage() {
        return seatunnelImage == null || seatunnelImage.isBlank()
                ? DEFAULT_SEATUNNEL_IMAGE
                : seatunnelImage;
    }

    public void setSeatunnelImage(String seatunnelImage) {
        this.seatunnelImage = seatunnelImage;
    }

    public String getHiveSqlImage() {
        return hiveSqlImage == null || hiveSqlImage.isBlank() ? DEFAULT_HIVE_SQL_IMAGE : hiveSqlImage;
    }

    public void setHiveSqlImage(String hiveSqlImage) {
        this.hiveSqlImage = hiveSqlImage;
    }

    public String getDockerNetwork() {
        return dockerNetwork;
    }

    public void setDockerNetwork(String dockerNetwork) {
        this.dockerNetwork = dockerNetwork;
    }

    public String getInternalBaseUrlEnv() {
        return internalBaseUrlEnv;
    }

    public void setInternalBaseUrlEnv(String internalBaseUrlEnv) {
        this.internalBaseUrlEnv = internalBaseUrlEnv;
    }

    public String getInternalTokenEnv() {
        return internalTokenEnv;
    }

    public void setInternalTokenEnv(String internalTokenEnv) {
        this.internalTokenEnv = internalTokenEnv;
    }

    public String getInternalBaseUrl() {
        if (internalBaseUrl != null && !internalBaseUrl.isBlank()) {
            return internalBaseUrl;
        }
        if (autoDeriveInDev && environment != null) {
            Integer serverPort = environment.getProperty("server.port", Integer.class);
            if (serverPort != null && serverPort == 0) {
                // server.port=0 随机端口时懒解析，WebServer 写入 local.server.port 后取真实端口
                return baseUrlResolver.resolveAutoDerived(environment);
            }
            return derivedInternalBaseUrl;
        }
        return internalBaseUrl;
    }

    public void setInternalBaseUrl(String internalBaseUrl) {
        this.internalBaseUrl = internalBaseUrl;
    }

    public String getInternalToken() {
        return internalToken;
    }

    public void setInternalToken(String internalToken) {
        this.internalToken = internalToken;
    }

    public List<String> getDockerVolumes() {
        return dockerVolumes;
    }

    public void setDockerVolumes(List<String> dockerVolumes) {
        this.dockerVolumes = dockerVolumes == null ? new ArrayList<>() : dockerVolumes;
    }

    public String getDockerMemoryLimit() {
        return dockerMemoryLimit == null ? "" : dockerMemoryLimit.trim();
    }

    public void setDockerMemoryLimit(String dockerMemoryLimit) {
        this.dockerMemoryLimit = dockerMemoryLimit;
    }

    @Nullable
    public Double getDockerCpuLimit() {
        return dockerCpuLimit;
    }

    public void setDockerCpuLimit(@Nullable Double dockerCpuLimit) {
        this.dockerCpuLimit = dockerCpuLimit;
    }
}

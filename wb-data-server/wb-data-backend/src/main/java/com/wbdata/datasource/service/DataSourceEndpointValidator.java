package com.wbdata.datasource.service;

import com.wbdata.common.security.CloudMetadataAddressGuard;
import com.wbdata.datasource.config.DataSourceSecurityProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据源连接目标安全校验器（防云元数据 SSRF 与平台自身基础设施越权访问）：
 * <ul>
 *     <li>无论何种环境，始终拒绝云元数据主机名/IP 与链路本地地址（169.254.0.0/16、fd00:ec2::254 等）；</li>
 *     <li>当 {@code wbdata.datasource.allow-internal-infra=false}（非 dev 默认）时，拒绝本机环回地址、
 *     平台自身元数据库主机、Kestra 主机以及配置的主机名黑名单（不区分端口，防止探测同容器其他端口）；允许合法的局域网/内网业务库。</li>
 * </ul>
 */
@Component
public class DataSourceEndpointValidator {

    private static final Pattern JDBC_HOST_PATTERN = Pattern.compile(
            "^jdbc:[a-zA-Z0-9_+-]+://(\\[[^\\]]+]|[^/:?#,\\s]+)");

    private final DataSourceSecurityProperties properties;
    @Nullable
    private final String metadataDbHost;
    @Nullable
    private final String kestraHost;

    @Autowired
    public DataSourceEndpointValidator(
            DataSourceSecurityProperties properties,
            @Value("${spring.datasource.url:}") String metadataJdbcUrl,
            @Value("${wbdata.offline.kestra.base-url:}") String kestraBaseUrl) {
        this.properties = properties == null ? new DataSourceSecurityProperties() : properties;
        this.metadataDbHost = parseJdbcHost(metadataJdbcUrl);
        this.kestraHost = parseHttpHost(kestraBaseUrl);
    }

    public void validate(@Nullable String rawHost,
                         @Nullable Integer port,
                         @Nullable Map<String, Object> connectionParams) {
        if (rawHost != null && !rawHost.isBlank()) {
            validateHost(rawHost, "数据源主机");
        }
        if (connectionParams != null) {
            Object metastoreUri = connectionParams.get("metastoreUri");
            if (metastoreUri instanceof String uriText && !uriText.isBlank()) {
                validateMetastoreUri(uriText);
            }
        }
    }

    void validateHost(String rawHost, String fieldLabel) {
        String normalizedHost = CloudMetadataAddressGuard.normalizeHost(rawHost);
        if (normalizedHost.isEmpty()) {
            return;
        }
        if (CloudMetadataAddressGuard.isBlockedMetadataHost(normalizedHost)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "禁止将云元数据地址作为" + fieldLabel);
        }

        boolean allowInternalInfra = properties.isAllowInternalInfra();
        if (!allowInternalInfra) {
            if ("localhost".equals(normalizedHost) || "0.0.0.0".equals(normalizedHost) || "::".equals(normalizedHost)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前环境禁止将本机环回地址作为" + fieldLabel);
            }
            if (isConfiguredBlockedHost(normalizedHost)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "禁止将平台内部服务地址作为" + fieldLabel + ": " + normalizedHost);
            }
            if (normalizedHost.equals(metadataDbHost)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "禁止将 WB-Data 自身元数据库作为业务" + fieldLabel);
            }
            if (normalizedHost.equals(kestraHost)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "禁止将 Kestra 调度服务地址作为" + fieldLabel);
            }
        }

        InetAddress[] resolved = resolveQuietly(normalizedHost);
        if (resolved != null) {
            validateResolvedAddresses(resolved, allowInternalInfra, fieldLabel);
        }
    }

    void validateResolvedAddresses(InetAddress[] addresses,
                                   boolean allowInternalInfra,
                                   String fieldLabel) {
        Set<String> blockedInfraIps = allowInternalInfra ? Set.of() : resolveBlockedInfraIps();
        for (InetAddress address : addresses) {
            if (CloudMetadataAddressGuard.isBlockedMetadataOrLinkLocal(address)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "禁止将云元数据或链路本地地址作为" + fieldLabel);
            }
            if (!allowInternalInfra) {
                if (address.isLoopbackAddress() || address.isAnyLocalAddress()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前环境禁止将本机环回地址作为" + fieldLabel);
                }
                if (!blockedInfraIps.isEmpty()
                        && blockedInfraIps.contains(CloudMetadataAddressGuard.canonicalIp(address))) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "禁止将平台内部基础设施地址作为" + fieldLabel);
                }
            }
        }
    }

    private void validateMetastoreUri(String rawUri) {
        for (String segment : rawUri.split(",")) {
            String trimmed = segment.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            URI uri;
            try {
                uri = URI.create(trimmed);
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Hive Metastore URI 格式无效");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Hive Metastore URI 缺少有效主机名");
            }
            validateHost(uri.getHost(), "Hive Metastore 地址");
        }
    }

    private boolean isConfiguredBlockedHost(String normalizedHost) {
        if (properties.getBlockedHosts() == null) {
            return false;
        }
        for (String blocked : properties.getBlockedHosts()) {
            if (blocked != null && normalizedHost.equals(CloudMetadataAddressGuard.normalizeHost(blocked))) {
                return true;
            }
        }
        return false;
    }

    private Set<String> resolveBlockedInfraIps() {
        Set<String> ips = new LinkedHashSet<>();
        addHostIps(ips, metadataDbHost);
        addHostIps(ips, kestraHost);
        if (properties.getBlockedHosts() != null) {
            for (String blocked : properties.getBlockedHosts()) {
                if (blocked != null && !blocked.isBlank()) {
                    addHostIps(ips, CloudMetadataAddressGuard.normalizeHost(blocked));
                }
            }
        }
        return ips;
    }

    private static void addHostIps(Set<String> ips, @Nullable String host) {
        if (host == null || host.isBlank()) {
            return;
        }
        InetAddress[] resolved = resolveQuietly(host);
        if (resolved != null) {
            for (InetAddress addr : resolved) {
                ips.add(CloudMetadataAddressGuard.canonicalIp(addr));
            }
        }
    }

    @Nullable
    static String parseJdbcHost(@Nullable String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return null;
        }
        Matcher matcher = JDBC_HOST_PATTERN.matcher(jdbcUrl.trim());
        if (!matcher.find()) {
            return null;
        }
        String host = CloudMetadataAddressGuard.normalizeHost(matcher.group(1));
        return host.isEmpty() ? null : host;
    }

    @Nullable
    static String parseHttpHost(@Nullable String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(baseUrl.trim());
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            String host = CloudMetadataAddressGuard.normalizeHost(uri.getHost());
            return host.isEmpty() ? null : host;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    @Nullable
    private static InetAddress[] resolveQuietly(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException ex) {
            return null;
        }
    }
}

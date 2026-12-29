package com.wbdata.alert.sender;

import com.wbdata.common.security.CloudMetadataAddressGuard;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * 校验并脱敏告警通知 Webhook 地址：
 * - 仅允许 http / https；
 * - 无论是否允许内网，始终拦截云元数据主机名与解析后的云元数据 IP（含 IPv4 映射 IPv6 与 AWS IPv6 元数据地址）；
 * - 当 allowPrivateNetwork=false 时拦截环回、链路本地、内网私有 IPv4/IPv6（含 IPv6 ULA fc00::/7）。
 */
public final class AlertEndpointValidator {

    private AlertEndpointValidator() {
    }

    public static URI validateAndParse(String rawUrl, boolean allowPrivateNetwork) {
        return validateAndParse(rawUrl, allowPrivateNetwork, false);
    }

    public static URI validateAndParse(String rawUrl, boolean allowPrivateNetwork, boolean requireResolvable) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Webhook 地址不能为空");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 2048) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Webhook 地址长度不能超过 2048 个字符");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Webhook 地址格式无效");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Webhook 地址仅支持 http 或 https 协议");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Webhook 地址缺少有效主机名");
        }
        String normalizedHost = CloudMetadataAddressGuard.normalizeHost(host);
        if (CloudMetadataAddressGuard.isBlockedMetadataHost(normalizedHost)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "禁止将云元数据地址作为告警 Webhook");
        }
        if (!allowPrivateNetwork && ("localhost".equals(normalizedHost) || normalizedHost.endsWith(".local"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前配置不允许使用内网或本机 Webhook 地址");
        }

        try {
            InetAddress[] resolved = InetAddress.getAllByName(normalizedHost);
            validateResolvedAddresses(resolved, allowPrivateNetwork);
        } catch (UnknownHostException ex) {
            if (requireResolvable) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Webhook 主机名无法解析：" + normalizedHost);
            }
        }
        return uri;
    }

    static void validateResolvedAddresses(InetAddress[] addresses, boolean allowPrivateNetwork) {
        for (InetAddress address : addresses) {
            if (isBlockedMetadataAddress(address)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "禁止将云元数据地址作为告警 Webhook");
            }
            if (!allowPrivateNetwork && isPrivateOrLocalAddress(address)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前配置不允许使用内网或本机 Webhook 地址");
            }
        }
    }

    static boolean isBlockedMetadataAddress(InetAddress address) {
        return CloudMetadataAddressGuard.isBlockedMetadataAddress(address);
    }

    static boolean isPrivateOrLocalAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        // IPv6 Unique Local Address (fc00::/7)
        if (bytes.length == 16 && (Byte.toUnsignedInt(bytes[0]) & 0xfe) == 0xfc) {
            return true;
        }
        // IPv4-mapped IPv6 address (::ffff:a.b.c.d)
        byte[] mappedIpv4 = CloudMetadataAddressGuard.extractIpv4Bytes(bytes);
        if (mappedIpv4 != null && bytes.length == 16) {
            try {
                InetAddress inner = InetAddress.getByAddress(mappedIpv4);
                return inner.isAnyLocalAddress()
                        || inner.isLoopbackAddress()
                        || inner.isLinkLocalAddress()
                        || inner.isSiteLocalAddress()
                        || inner.isMulticastAddress();
            } catch (UnknownHostException ignored) {
                return true;
            }
        }
        return false;
    }

    public static String maskEndpointUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            StringBuilder sb = new StringBuilder();
            if (uri.getScheme() != null) {
                sb.append(uri.getScheme()).append("://");
            }
            if (uri.getHost() != null) {
                sb.append(uri.getHost());
            }
            if (uri.getPort() > 0) {
                sb.append(":").append(uri.getPort());
            }
            String path = uri.getRawPath();
            if (path != null && !path.isEmpty()) {
                int lastSlash = path.lastIndexOf('/');
                if (lastSlash >= 0 && lastSlash < path.length() - 1) {
                    String prefix = path.substring(0, lastSlash + 1);
                    String lastSeg = path.substring(lastSlash + 1);
                    sb.append(prefix).append(maskTokenSegment(lastSeg));
                } else {
                    sb.append(path);
                }
            }
            if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
                sb.append("?***");
            }
            return sb.toString();
        } catch (IllegalArgumentException ex) {
            return "****";
        }
    }

    private static String maskTokenSegment(String segment) {
        if (segment.length() <= 4) {
            return "****";
        }
        if (segment.length() <= 10) {
            return "****" + segment.substring(segment.length() - 2);
        }
        return "****" + segment.substring(segment.length() - 4);
    }
}

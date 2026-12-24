package com.wbdata.alert.sender;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * 校验并脱敏告警通知 Webhook 地址：
 * - 仅允许 http / https；
 * - 无论是否允许内网，始终拦截云元数据主机名与解析后的云元数据 IP（含 IPv4 映射 IPv6 与 AWS IPv6 元数据地址）；
 * - 当 allowPrivateNetwork=false 时拦截环回、链路本地、内网私有 IPv4/IPv6（含 IPv6 ULA fc00::/7）。
 */
public final class AlertEndpointValidator {

    private static final Set<String> BLOCKED_METADATA_HOSTS = Set.of(
            "169.254.169.254",
            "169.254.170.2",
            "metadata.google.internal",
            "metadata.goog",
            "100.100.100.200",
            "fd00:ec2::254"
    );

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
        String normalizedHost = stripIpv6Brackets(host).toLowerCase(Locale.ROOT);
        if (BLOCKED_METADATA_HOSTS.contains(normalizedHost)) {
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
        if (address == null) {
            return false;
        }
        String hostAddress = address.getHostAddress().toLowerCase(Locale.ROOT);
        if (BLOCKED_METADATA_HOSTS.contains(hostAddress)) {
            return true;
        }
        byte[] bytes = address.getAddress();
        byte[] ipv4 = extractIpv4Bytes(bytes);
        if (ipv4 != null) {
            int b0 = Byte.toUnsignedInt(ipv4[0]);
            int b1 = Byte.toUnsignedInt(ipv4[1]);
            int b2 = Byte.toUnsignedInt(ipv4[2]);
            int b3 = Byte.toUnsignedInt(ipv4[3]);
            // AWS/GCP/Azure 169.254.169.254, ECS 169.254.170.2, Aliyun 100.100.100.200
            if ((b0 == 169 && b1 == 254 && b2 == 169 && b3 == 254)
                    || (b0 == 169 && b1 == 254 && b2 == 170 && b3 == 2)
                    || (b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200)) {
                return true;
            }
        }
        // AWS EC2 IPv6 IMDS: fd00:ec2::254
        if (bytes.length == 16
                && Byte.toUnsignedInt(bytes[0]) == 0xfd
                && Byte.toUnsignedInt(bytes[1]) == 0x00
                && Byte.toUnsignedInt(bytes[2]) == 0x0e
                && Byte.toUnsignedInt(bytes[3]) == 0xc2
                && Byte.toUnsignedInt(bytes[14]) == 0x02
                && Byte.toUnsignedInt(bytes[15]) == 0x54) {
            boolean middleZeros = true;
            for (int i = 4; i < 14; i++) {
                if (bytes[i] != 0) {
                    middleZeros = false;
                    break;
                }
            }
            if (middleZeros) {
                return true;
            }
        }
        return false;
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
        byte[] mappedIpv4 = extractIpv4Bytes(bytes);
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

    private static byte[] extractIpv4Bytes(byte[] bytes) {
        if (bytes.length == 4) {
            return bytes;
        }
        if (bytes.length == 16) {
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    return null;
                }
            }
            if ((bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff) {
                return new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
            }
        }
        return null;
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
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

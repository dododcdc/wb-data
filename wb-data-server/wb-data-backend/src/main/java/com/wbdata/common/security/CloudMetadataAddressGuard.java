package com.wbdata.common.security;

import org.springframework.lang.Nullable;

import java.net.InetAddress;
import java.util.Locale;
import java.util.Set;

/**
 * 共享云元数据与链路本地地址判定工具（供告警 Webhook 与数据源 SSRF 校验共用）。
 */
public final class CloudMetadataAddressGuard {

    private static final Set<String> BLOCKED_METADATA_HOSTS = Set.of(
            "169.254.169.254",
            "169.254.170.2",
            "metadata.google.internal",
            "metadata.goog",
            "100.100.100.200",
            "fd00:ec2::254"
    );

    private CloudMetadataAddressGuard() {
    }

    /**
     * 规范化主机名：去首尾空白、转小写、剥离 IPv6 方括号，并剥离 DNS 根域尾点（防 {@code localhost.} 绕过）。
     */
    public static String normalizeHost(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    public static boolean isBlockedMetadataHost(@Nullable String normalizedHost) {
        return normalizedHost != null && !normalizedHost.isEmpty() && BLOCKED_METADATA_HOSTS.contains(normalizedHost);
    }

    public static boolean isBlockedMetadataAddress(@Nullable InetAddress address) {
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
            for (int i = 4; i < 14; i++) {
                if (bytes[i] != 0) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    public static boolean isBlockedMetadataOrLinkLocal(@Nullable InetAddress address) {
        if (address == null) {
            return false;
        }
        if (isBlockedMetadataAddress(address) || address.isLinkLocalAddress()) {
            return true;
        }
        byte[] ipv4 = extractIpv4Bytes(address.getAddress());
        return ipv4 != null
                && Byte.toUnsignedInt(ipv4[0]) == 169
                && Byte.toUnsignedInt(ipv4[1]) == 254;
    }

    @Nullable
    public static byte[] extractIpv4Bytes(@Nullable byte[] bytes) {
        if (bytes == null) {
            return null;
        }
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

    public static String canonicalIp(InetAddress address) {
        byte[] ipv4 = extractIpv4Bytes(address.getAddress());
        if (ipv4 != null) {
            return Byte.toUnsignedInt(ipv4[0]) + "."
                    + Byte.toUnsignedInt(ipv4[1]) + "."
                    + Byte.toUnsignedInt(ipv4[2]) + "."
                    + Byte.toUnsignedInt(ipv4[3]);
        }
        return address.getHostAddress().toLowerCase(Locale.ROOT);
    }
}

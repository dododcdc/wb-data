package com.wbdata.offline.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析传输回连地址：显式配置（{@code WB_DATA_TRANSFER_INTERNAL_BASE_URL}）最高优先级；
 * 纯 dev profile（含 dev 且不含 prod）未显式配置时自动推导去基础设施方向的局域网 IPv4。
 */
public final class OfflineTransferBaseUrlResolver {

    private static final Logger log = LoggerFactory.getLogger(OfflineTransferBaseUrlResolver.class);
    private static final String DEFAULT_PROBE_HOST = "omarchy.local";
    private static final int DEFAULT_PROBE_PORT = 8090;
    private static final Pattern JDBC_HOST_PATTERN = Pattern.compile("jdbc:[a-zA-Z0-9]+://([^/:;?]+)");

    @FunctionalInterface
    public interface RouteProbe {
        InetAddress localAddressToward(String targetHost, int targetPort) throws Exception;
    }

    @FunctionalInterface
    public interface NicAddressSource {
        List<InetAddress> ipv4Addresses() throws Exception;
    }

    private final RouteProbe routeProbe;
    private final NicAddressSource nicAddressSource;

    public OfflineTransferBaseUrlResolver() {
        this(OfflineTransferBaseUrlResolver::udpRouteProbe, OfflineTransferBaseUrlResolver::readNicIpv4s);
    }

    public OfflineTransferBaseUrlResolver(RouteProbe routeProbe, NicAddressSource nicAddressSource) {
        this.routeProbe = routeProbe;
        this.nicAddressSource = nicAddressSource;
    }

    public String resolve(OfflineTransferProperties properties, Environment environment) {
        String explicit = properties.getInternalBaseUrl();
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        if (!isPureDevProfile(environment)) {
            return explicit;
        }
        return resolveAutoDerived(environment);
    }

    String resolveAutoDerived(Environment environment) {
        int serverPort = resolveServerPort(environment);
        InetAddress probed = probeLocalAddress(environment);
        if (isNonLoopbackIpv4(probed)) {
            String url = "http://" + probed.getHostAddress() + ":" + serverPort;
            log.info("dev profile 自动推导传输回连地址: {}（可通过 WB_DATA_TRANSFER_INTERNAL_BASE_URL 覆盖）", url);
            return url;
        }

        for (InetAddress candidate : listNicIpv4s()) {
            if (candidate instanceof Inet4Address
                    && !candidate.isLoopbackAddress()
                    && candidate.isSiteLocalAddress()) {
                String url = "http://" + candidate.getHostAddress() + ":" + serverPort;
                log.info("dev profile 通过网卡兜底自动推导传输回连地址: {}（可通过 WB_DATA_TRANSFER_INTERNAL_BASE_URL 覆盖）", url);
                return url;
            }
        }

        log.warn("dev profile 未能自动推导本机局域网回连地址，传输回连地址保持为空；"
                + "使用传输节点前请显式设置环境变量 WB_DATA_TRANSFER_INTERNAL_BASE_URL=http://<本机局域网IP>:"
                + serverPort + " 后重启后端");
        return null;
    }

    static boolean isPureDevProfile(Environment environment) {
        if (environment == null) {
            return false;
        }
        List<String> active = Arrays.asList(environment.getActiveProfiles());
        return active.contains("dev") && !active.contains("prod");
    }

    private InetAddress probeLocalAddress(Environment environment) {
        String kestraBaseUrl = environment.getProperty("wbdata.offline.kestra.base-url");
        String kestraHost = null;
        int kestraPort = DEFAULT_PROBE_PORT;
        if (kestraBaseUrl != null && !kestraBaseUrl.isBlank()) {
            try {
                URI uri = URI.create(kestraBaseUrl.trim());
                kestraHost = uri.getHost();
                if (uri.getPort() > 0) {
                    kestraPort = uri.getPort();
                }
            } catch (IllegalArgumentException ignored) {
                kestraHost = null;
            }
        }
        String jdbcHost = hostFromJdbcUrl(environment.getProperty("spring.datasource.url"));
        Set<String> candidates = new LinkedHashSet<>();
        for (String host : new String[]{kestraHost, jdbcHost, DEFAULT_PROBE_HOST}) {
            if (host != null && !host.isBlank()) {
                candidates.add(host.trim());
            }
        }

        for (String candidateHost : candidates) {
            int targetPort = candidateHost.equals(kestraHost) ? kestraPort : DEFAULT_PROBE_PORT;
            try {
                InetAddress address = routeProbe.localAddressToward(candidateHost, targetPort);
                if (isNonLoopbackIpv4(address)) {
                    return address;
                }
            } catch (Exception ex) {
                log.debug("传输回连地址 UDP 路由探测失败，尝试下一候选主机: host={}, reason={}",
                        candidateHost, ex.getMessage());
            }
        }
        return null;
    }

    private List<InetAddress> listNicIpv4s() {
        try {
            List<InetAddress> addresses = nicAddressSource.ipv4Addresses();
            return addresses == null ? List.of() : addresses;
        } catch (Exception ex) {
            log.debug("读取本机网卡 IPv4 地址失败: reason={}", ex.getMessage());
            return List.of();
        }
    }

    private static String hostFromJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return null;
        }
        Matcher matcher = JDBC_HOST_PATTERN.matcher(jdbcUrl.trim());
        return matcher.find() ? matcher.group(1) : null;
    }

    private static int resolveServerPort(Environment environment) {
        Integer localPort = environment.getProperty("local.server.port", Integer.class);
        if (localPort != null && localPort > 0) {
            return localPort;
        }
        Integer serverPort = environment.getProperty("server.port", Integer.class);
        return serverPort == null || serverPort <= 0 ? 8080 : serverPort;
    }

    private static boolean isNonLoopbackIpv4(InetAddress address) {
        return address instanceof Inet4Address
                && !address.isLoopbackAddress()
                && !address.isLinkLocalAddress();
    }

    private static InetAddress udpRouteProbe(String targetHost, int targetPort) throws IOException {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(InetAddress.getByName(targetHost), targetPort);
            return socket.getLocalAddress();
        }
    }

    private static List<InetAddress> readNicIpv4s() throws IOException {
        List<InetAddress> result = new ArrayList<>();
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces != null && interfaces.hasMoreElements()) {
            NetworkInterface nic = interfaces.nextElement();
            if (!nic.isUp() || nic.isLoopback()) {
                continue;
            }
            Enumeration<InetAddress> addresses = nic.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress address = addresses.nextElement();
                if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                    result.add(address);
                }
            }
        }
        return result;
    }
}

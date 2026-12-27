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
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析传输回连地址：显式配置（{@code WB_DATA_TRANSFER_INTERNAL_BASE_URL}）最高优先级；
 * dev profile 未显式配置时自动推导去基础设施方向的 Mac/宿主机局域网 IPv4，避免容器内误用回环或网关地址。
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
        if (environment == null
                || !Arrays.asList(environment.getActiveProfiles()).contains("dev")) {
            return explicit;
        }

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
        return explicit;
    }

    private InetAddress probeLocalAddress(Environment environment) {
        String kestraBaseUrl = environment.getProperty("wbdata.offline.kestra.base-url");
        String host = null;
        int port = DEFAULT_PROBE_PORT;
        if (kestraBaseUrl != null && !kestraBaseUrl.isBlank()) {
            try {
                URI uri = URI.create(kestraBaseUrl.trim());
                host = uri.getHost();
                if (uri.getPort() > 0) {
                    port = uri.getPort();
                }
            } catch (IllegalArgumentException ignored) {
                host = null;
            }
        }
        if (host == null || host.isBlank()) {
            host = hostFromJdbcUrl(environment.getProperty("spring.datasource.url"));
        }
        if (host == null || host.isBlank()) {
            host = DEFAULT_PROBE_HOST;
            port = DEFAULT_PROBE_PORT;
        }
        try {
            return routeProbe.localAddressToward(host, port);
        } catch (Exception ex) {
            log.debug("传输回连地址 UDP 路由探测失败，转入网卡兜底: host={}, reason={}", host, ex.getMessage());
            return null;
        }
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
        Integer port = environment.getProperty("server.port", Integer.class);
        return port == null || port <= 0 ? 8080 : port;
    }

    private static boolean isNonLoopbackIpv4(InetAddress address) {
        return address instanceof Inet4Address
                && !address.isLoopbackAddress()
                && !address.isLinkLocalAddress();
    }

    private static InetAddress udpRouteProbe(String targetHost, int targetPort) throws IOException {
        // UDP connect 只查本机路由表，不发送任何网络数据包
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(InetAddress.getByName(targetHost), targetPort);
            return socket.getLocalAddress();
        }
    }

    private static List<InetAddress> readNicIpv4s() throws IOException {
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        List<InetAddress> result = new ArrayList<>();
        if (interfaces == null) {
            return result;
        }
        while (interfaces.hasMoreElements()) {
            NetworkInterface nic = interfaces.nextElement();
            if (!nic.isUp() || nic.isLoopback()) {
                continue;
            }
            Enumeration<InetAddress> addresses = nic.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress address = addresses.nextElement();
                if (address instanceof Inet4Address) {
                    result.add(address);
                }
            }
        }
        return result;
    }
}

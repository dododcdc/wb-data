package com.wbdata.offline.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.offline.execution.dto.DebugExecutionRequest;
import com.wbdata.offline.kestra.KestraClient;
import com.wbdata.offline.parameter.service.ExecutionParameterSnapshotRegistry;
import com.wbdata.offline.parameter.service.FlowParameterSnapshotStore;
import com.wbdata.offline.repo.service.OfflineRepoStatusService;
import com.wbdata.offline.repo.service.RepoLockManager;
import com.wbdata.offline.service.OfflineExecutionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfflineTransferBaseUrlResolverTest {

    private static InetAddress ipv4(String dotted) throws Exception {
        return InetAddress.getByAddress(parseIpv4Bytes(dotted));
    }

    private static byte[] parseIpv4Bytes(String dotted) {
        String[] parts = dotted.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = (byte) Integer.parseInt(parts[i]);
        }
        return bytes;
    }

    @Test
    void explicitBaseUrlAlwaysWinsAndNeverTriggersProbeInDevOrNonDev() {
        for (String profile : List.of("dev", "prod", "default")) {
            AtomicInteger probeCalls = new AtomicInteger();
            OfflineTransferProperties props = new OfflineTransferProperties();
            props.setInternalBaseUrl("http://10.8.0.2:18080/");
            props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
                probeCalls.incrementAndGet();
                return ipv4("192.168.1.4");
            }, () -> {
                probeCalls.incrementAndGet();
                return List.of(ipv4("192.168.1.4"));
            }));
            MockEnvironment env = new MockEnvironment().withProperty("server.port", "18082");
            env.setActiveProfiles(profile);
            props.setEnvironment(env);
            props.afterPropertiesSet();

            assertThat(props.getInternalBaseUrl()).isEqualTo("http://10.8.0.2:18080/");
            assertThat(probeCalls).hasValue(0);
        }
    }

    @ParameterizedTest
    @CsvSource(value = {
            "18082,http://192.168.1.4:18082",
            "8080,http://192.168.1.4:8080",
            "9090,http://192.168.1.4:9090",
            "'',http://192.168.1.4:8080"
    })
    void devAutoDerivesLanIpv4FromRouteProbeAndUsesServerPort(String serverPort, String expectedUrl) {
        MockEnvironment env = new MockEnvironment().withProperty(
                "wbdata.offline.kestra.base-url", "http://192.168.1.5:8090");
        env.setActiveProfiles("dev");
        if (serverPort != null && !serverPort.isEmpty()) {
            env.setProperty("server.port", serverPort);
        }
        String[] probedHost = new String[1];
        OfflineTransferProperties props = new OfflineTransferProperties();
        props.setInternalBaseUrl("");
        props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
            probedHost[0] = host;
            return ipv4("192.168.1.4");
        }, () -> {
            throw new AssertionError("网卡兜底不应在路由探测成功时调用");
        }));
        props.setEnvironment(env);
        props.afterPropertiesSet();

        assertThat(props.getInternalBaseUrl()).isEqualTo(expectedUrl);
        assertThat(probedHost[0]).isEqualTo("192.168.1.5");
        assertThat(props.getInternalBaseUrl()).doesNotContain("host.docker.internal", "omarchy.local");
    }

    @Test
    void devRouteProbeTargetFallsBackToDatasourceHostAndDefaultInfraHost() throws Exception {
        for (String dsUrl : List.of("jdbc:mysql://192.168.1.5:3306/wb_data?useSSL=false", "jdbc:mysql://omarchy.local:3306/wb_data")) {
            MockEnvironment env = new MockEnvironment().withProperty("spring.datasource.url", dsUrl);
            env.setActiveProfiles("dev");
            String[] probedHost = new String[1];
            OfflineTransferProperties props = new OfflineTransferProperties();
            props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
                probedHost[0] = host;
                return ipv4("192.168.1.4");
            }, List::of));
            props.setEnvironment(env);
            props.afterPropertiesSet();

            assertThat(probedHost[0]).isEqualTo(dsUrl.contains("omarchy.local") ? "omarchy.local" : "192.168.1.5");
        }

        MockEnvironment defaultEnv = new MockEnvironment();
        defaultEnv.setActiveProfiles("dev");
        String[] defaultHost = new String[1];
        OfflineTransferProperties defaultProps = new OfflineTransferProperties();
        defaultProps.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
            defaultHost[0] = host;
            return ipv4("192.168.1.4");
        }, List::of));
        defaultProps.setEnvironment(defaultEnv);
        defaultProps.afterPropertiesSet();
        assertThat(defaultHost[0]).isEqualTo("omarchy.local");
        assertThat(defaultProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:8080");
    }

    @Test
    void devFallsBackToNicSiteLocalIpv4WhenProbeFailsOrReturnsLoopback() throws Exception {
        for (int mode = 0; mode < 2; mode++) {
            final int m = mode;
            MockEnvironment env = new MockEnvironment().withProperty("server.port", "18082");
            env.setActiveProfiles("dev");
            OfflineTransferProperties props = new OfflineTransferProperties();
            props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
                if (m == 0) {
                    throw new java.net.SocketException("network unreachable");
                }
                return ipv4("127.0.0.1");
            }, () -> List.of(
                    ipv4("127.0.0.1"),
                    ipv4("169.254.10.2"),
                    ipv4("192.168.1.4")
            )));
            props.setEnvironment(env);
            props.afterPropertiesSet();

            assertThat(props.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18082");
        }
    }

    @Test
    void devTotalFailureStaysEmptyAndTransferPrecheckStillRejectsWithChinese400() throws Exception {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        OfflineTransferProperties props = new OfflineTransferProperties();
        props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
            throw new java.net.SocketException("no route");
        }, () -> List.of(ipv4("127.0.0.1"))));
        props.setEnvironment(env);
        props.afterPropertiesSet();

        assertThat(props.getInternalBaseUrl()).isNullOrEmpty();
        assertTransferPrecheckRejects(props);
    }

    @Test
    void nonDevProfileWithoutExplicitUrlStaysEmptyAndKeepsPrecheck400() throws Exception {
        for (String profile : new String[]{"prod", "default", null}) {
            MockEnvironment env = new MockEnvironment();
            if (profile != null) {
                env.setActiveProfiles(profile);
            }
            OfflineTransferProperties props = new OfflineTransferProperties();
            props.setInternalBaseUrl("");
            props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
                throw new AssertionError("非 dev profile 不应做路由探测");
            }, () -> {
                throw new AssertionError("非 dev profile 不应遍历网卡");
            }));
            props.setEnvironment(env);
            props.afterPropertiesSet();

            assertThat(props.getInternalBaseUrl()).isBlank();
            assertTransferPrecheckRejects(props);
        }
    }

    @Test
    void devYamlBindsDockerVolumesDefaultAndAutoDerivesBaseUrlWithPlaceholderPriority() throws Exception {
        List<PropertySource<?>> yamlSources = new YamlPropertySourceLoader()
                .load("application-dev.yml", new ClassPathResource("application-dev.yml"));

        MockEnvironment env = new MockEnvironment().withProperty("server.port", "18082");
        yamlSources.forEach(ps -> env.getPropertySources().addLast(ps));
        env.setActiveProfiles("dev");
        env.setProperty("wbdata.offline.transfer.internal-token", "test-sentinel-internal-token");

        OfflineTransferProperties props = Binder.get(env)
                .bind("wbdata.offline.transfer", OfflineTransferProperties.class)
                .orElseGet(OfflineTransferProperties::new);
        props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> ipv4("192.168.1.4"), List::of));
        props.setEnvironment(env);
        props.afterPropertiesSet();

        assertThat(props.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18082");
        assertThat(props.getDockerVolumes()).containsExactly("wb-data_hive-warehouse:/opt/hive/data/warehouse");
        assertThat(props.getInternalToken() != null && !props.getInternalToken().isEmpty()
                && "test-sentinel-internal-token".equals(props.getInternalToken())).isTrue();

        MockEnvironment envWithExplicit = new MockEnvironment()
                .withProperty("server.port", "18082")
                .withProperty("WB_DATA_TRANSFER_INTERNAL_BASE_URL", "http://192.168.1.99:9999");
        yamlSources.forEach(ps -> envWithExplicit.getPropertySources().addLast(ps));
        envWithExplicit.setActiveProfiles("dev");
        OfflineTransferProperties explicitProps = Binder.get(envWithExplicit)
                .bind("wbdata.offline.transfer", OfflineTransferProperties.class)
                .orElseGet(OfflineTransferProperties::new);
        explicitProps.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
            throw new AssertionError("显式环境变量存在时不应触发探测");
        }, List::of));
        explicitProps.setEnvironment(envWithExplicit);
        explicitProps.afterPropertiesSet();

        assertThat(explicitProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.99:9999");
    }

    @Test
    void devServerPortZeroUsesLocalServerPortLazilyAfterWebServerStarts() throws Exception {
        MockEnvironment env = new MockEnvironment().withProperty("server.port", "0");
        env.setActiveProfiles("dev");
        OfflineTransferBaseUrlResolver resolver = new OfflineTransferBaseUrlResolver(
                (host, port) -> ipv4("192.168.1.4"), List::of);

        assertThat(resolver.resolve(liveProps(env, "192.168.1.4"), env)).isEqualTo("http://192.168.1.4:8080");

        MockEnvironment readyEnv = new MockEnvironment()
                .withProperty("server.port", "0")
                .withProperty("local.server.port", "18765");
        readyEnv.setActiveProfiles("dev");
        OfflineTransferProperties readyProps = liveProps(readyEnv, "192.168.1.4");
        readyProps.setEnvironment(readyEnv);
        readyProps.afterPropertiesSet();
        assertThat(readyProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18765");

        MockEnvironment bothPortsEnv = new MockEnvironment()
                .withProperty("server.port", "18082")
                .withProperty("local.server.port", "18765");
        bothPortsEnv.setActiveProfiles("dev");
        OfflineTransferProperties bothPortsProps = liveProps(bothPortsEnv, "192.168.1.4");
        bothPortsProps.setEnvironment(bothPortsEnv);
        bothPortsProps.afterPropertiesSet();
        assertThat(bothPortsProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18765");

        // 模拟 WebServer 启动前 afterPropertiesSet（server.port=0 时 local.server.port 尚未写入），启动后再读 getter
        OfflineTransferProperties lazyProps = liveProps(env, "192.168.1.4");
        lazyProps.setEnvironment(env);
        lazyProps.afterPropertiesSet();
        assertThat(lazyProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:8080");
        env.setProperty("local.server.port", "18765");
        assertThat(lazyProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18765");
    }

    private static OfflineTransferProperties liveProps(MockEnvironment env, String ip) throws Exception {
        OfflineTransferProperties p = new OfflineTransferProperties();
        p.setInternalBaseUrl("");
        p.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> ipv4(ip), List::of));
        p.setEnvironment(env);
        return p;
    }

    @Test
    void devProbeTriesOrderedDeduplicatedHostsAndFallsThroughFailedKestraToJdbcHost() throws Exception {
        MockEnvironment env = new MockEnvironment()
                .withProperty("wbdata.offline.kestra.base-url", "http://kestra-first.internal:8090")
                .withProperty("spring.datasource.url", "jdbc:mysql://jdbc-second.internal:3306/wb_data")
                .withProperty("server.port", "18082");
        env.setActiveProfiles("dev");

        List<String> triedHosts = new java.util.ArrayList<>();
        OfflineTransferProperties props = new OfflineTransferProperties();
        props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
            triedHosts.add(host);
            if ("kestra-first.internal".equals(host)) {
                throw new java.net.SocketException("no route to kestra host");
            }
            return ipv4("192.168.1.4");
        }, () -> {
            throw new AssertionError("候选主机 jdbc-second 探测成功时不应触发网卡兜底");
        }));
        props.setEnvironment(env);
        props.afterPropertiesSet();

        assertThat(props.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18082");
        assertThat(triedHosts).containsExactly("kestra-first.internal", "jdbc-second.internal");

        // Kestra 与 JDBC host 相同则去重；两者失败继续尝试 omarchy.local
        MockEnvironment sameHostEnv = new MockEnvironment()
                .withProperty("wbdata.offline.kestra.base-url", "http://same-host.internal:8090")
                .withProperty("spring.datasource.url", "jdbc:mysql://same-host.internal:3306/wb_data")
                .withProperty("server.port", "18082");
        sameHostEnv.setActiveProfiles("dev");
        List<String> dedupTried = new java.util.ArrayList<>();
        OfflineTransferProperties dedupProps = new OfflineTransferProperties();
        dedupProps.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
            dedupTried.add(host);
            if ("same-host.internal".equals(host)) {
                throw new java.net.SocketException("no route");
            }
            return ipv4("192.168.1.4");
        }, List::of));
        dedupProps.setEnvironment(sameHostEnv);
        dedupProps.afterPropertiesSet();
        assertThat(dedupProps.getInternalBaseUrl()).isEqualTo("http://192.168.1.4:18082");
        assertThat(dedupTried).containsExactly("same-host.internal", "omarchy.local");
    }

    @Test
    void devWithProdAlsoActiveDoesNotAutoDeriveAndKeepsPrecheck400() throws Exception {
        MockEnvironment env = new MockEnvironment().withProperty("server.port", "18082");
        env.setActiveProfiles("dev", "prod");
        OfflineTransferProperties props = new OfflineTransferProperties();
        props.setInternalBaseUrl("");
        props.setBaseUrlResolver(new OfflineTransferBaseUrlResolver((host, port) -> {
            throw new AssertionError("dev+prod 同时激活时不应做路由探测");
        }, () -> {
            throw new AssertionError("dev+prod 同时激活时不应遍历网卡");
        }));
        props.setEnvironment(env);
        props.afterPropertiesSet();

        assertThat(props.getInternalBaseUrl()).isNullOrEmpty();
        assertTransferPrecheckRejects(props);
    }

    private static void assertTransferPrecheckRejects(OfflineTransferProperties props) {
        KestraClient kestraClient = mock(KestraClient.class);
        when(kestraClient.supportsTaskType("io.kestra.plugin.scripts.runner.docker.Docker")).thenReturn(true);
        OfflineProperties offlineProperties = new OfflineProperties();
        OfflineRepoStatusService repoStatusService = mock(OfflineRepoStatusService.class);
        when(repoStatusService.getCurrentBranch(1L)).thenReturn("main");
        OfflineExecutionService service = new OfflineExecutionService(
                kestraClient, new OfflineKestraProperties(), offlineProperties, repoStatusService,
                new FlowParameterSnapshotStore(new ObjectMapper()),
                mock(ExecutionParameterSnapshotRegistry.class),
                props, new RepoLockManager()
        );
        String content = """
                id: transfer_check
                namespace: pg-1
                tasks:
                  - id: transfer_1
                    type: io.kestra.plugin.scripts.shell.Commands
                    description: "[wbdata-meta] nodeKind=TRANSFER;transferConfigPath=transfers/transfer_check/transfer_1.transfer.json"
                    namespaceFiles:
                      enabled: true
                      include:
                        - transfers/transfer_check/transfer_1.transfer.json
                    taskRunner:
                      type: io.kestra.plugin.scripts.runner.docker.Docker
                """;
        assertThatThrownBy(() -> service.createDebugExecution(new DebugExecutionRequest(
                1L, "_flows/transfer_check/flow.yaml", content,
                List.of("transfer_1"), "SELECTED", Map.of(), null, null), 7L))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                    assertThat(ex.getStatusCode().value()).isEqualTo(400);
                    assertThat(ex.getReason()).contains("当前服务未配置传输节点回调地址", "WB_DATA_TRANSFER_INTERNAL_BASE_URL");
                });
        verify(kestraClient, never()).upsertFlow(anyString());
        verify(kestraClient, never()).createExecution(anyString(), anyString());
    }
}

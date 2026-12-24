package com.wbdata.alert.sender;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AlertEndpointValidatorTest {

    @Test
    void validatesSchemesAndBlocksMetadataHost() {
        assertThat(AlertEndpointValidator.validateAndParse("https://open.feishu.cn/open-apis/bot/v2/hook/abcdef123456", false))
                .hasHost("open.feishu.cn");

        assertThatThrownBy(() -> AlertEndpointValidator.validateAndParse("ftp://example.com/hook", true))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("http 或 https");

        assertThatThrownBy(() -> AlertEndpointValidator.validateAndParse("http://169.254.169.254/latest/meta-data", true))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("云元数据");

        assertThatThrownBy(() -> AlertEndpointValidator.validateAndParse("http://[fd00:ec2::254]/latest/meta-data", true))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("云元数据");

        assertThatThrownBy(() -> AlertEndpointValidator.validateAndParse("http://[::ffff:169.254.169.254]/latest/meta-data", true))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("云元数据");

        assertThatThrownBy(() -> AlertEndpointValidator.validateAndParse("http://127.0.0.1:8080/hook", false))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("内网或本机");

        assertThat(AlertEndpointValidator.validateAndParse("http://127.0.0.1:8080/hook", true))
                .hasHost("127.0.0.1");
    }

    @Test
    void blocksResolvedMetadataAndIpv6UlaAddresses() throws Exception {
        InetAddress metadataV4 = InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254});
        InetAddress metadataMappedV6 = InetAddress.getByAddress(new byte[]{
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff,
                (byte) 169, (byte) 254, (byte) 169, (byte) 254
        });
        InetAddress ulaV6 = InetAddress.getByName("fd12:3456:789a::1");

        assertThatThrownBy(() -> AlertEndpointValidator.validateResolvedAddresses(new InetAddress[]{metadataV4}, true))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("云元数据");

        assertThatThrownBy(() -> AlertEndpointValidator.validateResolvedAddresses(new InetAddress[]{metadataMappedV6}, true))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("云元数据");

        assertThatThrownBy(() -> AlertEndpointValidator.validateResolvedAddresses(new InetAddress[]{ulaV6}, false))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("内网或本机");
    }

    @Test
    void masksWebhookTokenAndQueryParams() {
        assertThat(AlertEndpointValidator.maskEndpointUrl(
                "https://open.feishu.cn/open-apis/bot/v2/hook/1234567890abcdef"))
                .isEqualTo("https://open.feishu.cn/open-apis/bot/v2/hook/****cdef");

        assertThat(AlertEndpointValidator.maskEndpointUrl(
                "https://oapi.dingtalk.com/robot/send?access_token=secret123"))
                .isEqualTo("https://oapi.dingtalk.com/robot/****?***");
    }
}

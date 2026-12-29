package com.wbdata.datasource.service;

import com.wbdata.datasource.config.DataSourceSecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataSourceEndpointValidatorTest {

    @Test
    void alwaysRejectsCloudMetadataTrailingDotsAndLinkLocalTargetsEvenWhenInternalInfraAllowed() throws Exception {
        DataSourceSecurityProperties devProps = new DataSourceSecurityProperties();
        devProps.setAllowInternalInfra(true);
        DataSourceEndpointValidator validator = new DataSourceEndpointValidator(
                devProps, "jdbc:mysql://omarchy.local:3306/wb_data", "http://omarchy.local:8090");

        for (String badHost : List.of(
                "169.254.169.254",
                "169.254.170.2",
                "100.100.100.200",
                "metadata.google.internal",
                "metadata.google.internal.",
                "[fd00:ec2::254]")) {
            assertThatThrownBy(() -> validator.validate(badHost, 80, null))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }

        // Link-local resolved IP (e.g. via DNS) is also rejected.
        InetAddress linkLocal = InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, 1, 10});
        assertThatThrownBy(() -> validator.validateResolvedAddresses(new InetAddress[]{linkLocal}, true, "数据源主机"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));

        // Dev mode still allows local/LAN hosts (including shared dev MySQL).
        assertThatCode(() -> validator.validate("localhost", 3306, null)).doesNotThrowAnyException();
        assertThatCode(() -> validator.validate("omarchy.local", 3306, null)).doesNotThrowAnyException();
    }

    @Test
    void blocksSelfMetadataDbAnyPortTrailingDotsMalformedMetastoreAndLoopbackInProductionMode() {
        DataSourceSecurityProperties prodProps = new DataSourceSecurityProperties();
        prodProps.setAllowInternalInfra(false);
        DataSourceEndpointValidator validator = new DataSourceEndpointValidator(
                prodProps,
                "jdbc:mysql://meta-db:3306/wb_data?sslMode=REQUIRED",
                "http://kestra:8080");

        // Own metadata DB host blocked regardless of port or DNS trailing dot
        for (String blockedTarget : List.of("meta-db", "meta-db.", "mysql", "mysql.", "localhost.", "kestra-postgres", "kestra", "backend", "nginx", "localhost", "127.0.0.1", "[::1]")) {
            assertThatThrownBy(() -> validator.validate(blockedTarget, 33060, null))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }

        // Blocked / malformed / hostless metastoreUri values are all rejected (never swallowed)
        for (String badMetastore : List.of(
                "thrift://169.254.169.254:9083",
                "thrift://169.254.169.254:9083?a=|",
                "thrift:///warehouse",
                "not a valid uri")) {
            assertThatThrownBy(() -> validator.validate(
                    "192.168.10.20", 10000, Map.of("metastoreUri", badMetastore)))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }

        // Legitimate intranet business databases and metastores remain allowed
        assertThatCode(() -> validator.validate("192.168.10.20", 3306, null)).doesNotThrowAnyException();
        assertThatCode(() -> validator.validate("10.20.30.40", 5432, null)).doesNotThrowAnyException();
        assertThatCode(() -> validator.validate("bi-rds.corp.internal", 3306, null)).doesNotThrowAnyException();
        assertThatCode(() -> validator.validate(
                "192.168.10.20", 10000, Map.of("metastoreUri", "thrift://hive-ms.corp.internal:9083")))
                .doesNotThrowAnyException();
    }
}

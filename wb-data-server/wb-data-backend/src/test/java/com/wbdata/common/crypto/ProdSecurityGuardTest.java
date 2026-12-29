package com.wbdata.common.crypto;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProdSecurityGuardTest {

    @Test
    void rejectsKnownDevPlaceholderSecretsAndAllowsRealValues() {
        assertThatThrownBy(() -> ProdSecurityGuard.validateProductionSecret(
                "wb-data-local-dev-secret-key-do-not-use-in-prod", "WB_DATA_SECRET_KEY"))
                .isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> ProdSecurityGuard.validateProductionSecret(
                "wb-data-local-dev-internal-token", "WB_DATA_TRANSFER_INTERNAL_TOKEN"))
                .isInstanceOf(IllegalStateException.class);

        assertThatCode(() -> ProdSecurityGuard.validateProductionSecret(
                "strong-random-production-secret-value", "WB_DATA_SECRET_KEY"))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsBlankShortAndExamplePlaceholderSecrets() {
        assertThatThrownBy(() -> ProdSecurityGuard.validateProductionSecret("   ", "WB_DATA_TRANSFER_INTERNAL_TOKEN"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WB_DATA_TRANSFER_INTERNAL_TOKEN");

        assertThatThrownBy(() -> ProdSecurityGuard.validateProductionSecret(
                "replace-with-strong-internal-token", "WB_DATA_TRANSFER_INTERNAL_TOKEN"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WB_DATA_TRANSFER_INTERNAL_TOKEN");

        assertThatThrownBy(() -> ProdSecurityGuard.validateProductionSecret("short-key", "WB_DATA_SECRET_KEY"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WB_DATA_SECRET_KEY");
    }

    @Test
    void runnerValidatesSecretsAndRejectsContainerHostRewriteInProd() {
        SecurityProperties props = new SecurityProperties();
        props.setSecretKey("strong-random-production-secret-value");

        assertThatThrownBy(() -> new ProdSecurityGuard(props, "dev-transfer-token").run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WB_DATA_TRANSFER_INTERNAL_TOKEN");

        assertThatThrownBy(() -> new ProdSecurityGuard(props, "", "").run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WB_DATA_TRANSFER_INTERNAL_TOKEN");

        assertThatThrownBy(() -> new ProdSecurityGuard(
                props, "strong-random-internal-token", "host.docker.internal").run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE");

        assertThatCode(() -> new ProdSecurityGuard(
                props, "strong-random-internal-token", "").run(null))
                .doesNotThrowAnyException();
    }
}

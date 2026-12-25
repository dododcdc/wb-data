package com.wbdata.common.crypto;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProdSecurityGuardTest {

    @Test
    void rejectsKnownDevPlaceholderSecretsAndAllowsRealValues() {
        assertThatThrownBy(() -> ProdSecurityGuard.validateNotDevPlaceholder(
                "wb-data-local-dev-secret-key-do-not-use-in-prod", "WB_DATA_SECRET_KEY"))
                .isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> ProdSecurityGuard.validateNotDevPlaceholder(
                "wb-data-local-dev-internal-token", "WB_DATA_TRANSFER_INTERNAL_TOKEN"))
                .isInstanceOf(IllegalStateException.class);

        assertThatCode(() -> ProdSecurityGuard.validateNotDevPlaceholder(
                "strong-random-production-secret-value", "WB_DATA_SECRET_KEY"))
                .doesNotThrowAnyException();
    }

    @Test
    void runnerValidatesBothSecretKeyAndTransferInternalToken() {
        SecurityProperties props = new SecurityProperties();
        props.setSecretKey("strong-random-production-secret-value");

        assertThatThrownBy(() -> new ProdSecurityGuard(props, "dev-transfer-token").run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WB_DATA_TRANSFER_INTERNAL_TOKEN");

        assertThatCode(() -> new ProdSecurityGuard(props, "strong-random-internal-token").run(null))
                .doesNotThrowAnyException();
    }
}

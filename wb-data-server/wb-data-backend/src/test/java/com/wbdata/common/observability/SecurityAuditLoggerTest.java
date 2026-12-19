package com.wbdata.common.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityAuditLoggerTest {

    @Test
    void sanitizesControlCharsBlanksAndLongValues() {
        assertThat(SecurityAuditLogger.sanitize(null)).isEqualTo("-");
        assertThat(SecurityAuditLogger.sanitize("   ")).isEqualTo("-");
        assertThat(SecurityAuditLogger.sanitize("ok\r\nforged\tline")).isEqualTo("ok  forged line");
        assertThat(SecurityAuditLogger.sanitize("a".repeat(300))).hasSize(256);
    }
}

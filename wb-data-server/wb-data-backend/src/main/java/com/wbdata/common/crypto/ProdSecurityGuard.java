package com.wbdata.common.crypto;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 非 dev 环境启动防呆校验：拒绝使用仓库内置的本地开发占位密钥或内部令牌。
 */
@Component
@Profile("!dev")
@Order(-100)
public class ProdSecurityGuard implements ApplicationRunner {

    private static final Set<String> FORBIDDEN_DEV_SECRETS = Set.of(
            "wb-data-local-dev-secret-key-do-not-use-in-prod",
            "wb-data-local-dev-internal-token",
            "dev-transfer-token"
    );

    private final SecurityProperties securityProperties;
    private final String transferInternalToken;

    public ProdSecurityGuard(
            SecurityProperties securityProperties,
            @Value("${wbdata.offline.transfer.internal-token:}") String transferInternalToken) {
        this.securityProperties = securityProperties;
        this.transferInternalToken = transferInternalToken;
    }

    @Override
    public void run(ApplicationArguments args) {
        validateNotDevPlaceholder(securityProperties.getSecretKey(), "WB_DATA_SECRET_KEY");
        validateNotDevPlaceholder(transferInternalToken, "WB_DATA_TRANSFER_INTERNAL_TOKEN");
    }

    static void validateNotDevPlaceholder(String value, String envName) {
        if (value != null && FORBIDDEN_DEV_SECRETS.contains(value.trim())) {
            throw new IllegalStateException("非 dev 环境禁止使用本地开发占位密钥: " + envName);
        }
    }
}

package com.wbdata.common.crypto;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * 非 dev 环境启动防呆校验：
 * <ul>
 *     <li>拒绝缺失、过短、仓库内置本地开发占位值或 {@code .env.prod.example} 示例占位值的密钥与内部令牌；</li>
 *     <li>拒绝在生产环境启用仅限本地开发的 {@code WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE}。</li>
 * </ul>
 */
@Component
@Profile("!dev")
@Order(-100)
public class ProdSecurityGuard implements ApplicationRunner {

    static final int MIN_SECRET_LENGTH = 16;

    private static final Set<String> FORBIDDEN_DEV_SECRETS = Set.of(
            "wb-data-local-dev-secret-key-do-not-use-in-prod",
            "wb-data-local-dev-internal-token",
            "dev-transfer-token"
    );

    private static final String EXAMPLE_PLACEHOLDER_PREFIX = "replace-with-";

    private final SecurityProperties securityProperties;
    private final String transferInternalToken;
    private final String containerHostRewrite;

    @Autowired
    public ProdSecurityGuard(
            SecurityProperties securityProperties,
            @Value("${wbdata.offline.transfer.internal-token:}") String transferInternalToken,
            @Value("${wbdata.offline.transfer.container-host-rewrite:}") String containerHostRewrite) {
        this.securityProperties = securityProperties;
        this.transferInternalToken = transferInternalToken;
        this.containerHostRewrite = containerHostRewrite;
    }

    ProdSecurityGuard(SecurityProperties securityProperties, String transferInternalToken) {
        this(securityProperties, transferInternalToken, "");
    }

    @Override
    public void run(ApplicationArguments args) {
        validateProductionSecret(securityProperties.getSecretKey(), "WB_DATA_SECRET_KEY");
        validateProductionSecret(transferInternalToken, "WB_DATA_TRANSFER_INTERNAL_TOKEN");
        validateNoContainerHostRewrite(containerHostRewrite);
    }

    static void validateProductionSecret(String value, String envName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("非 dev 环境必须显式配置强密钥: " + envName);
        }
        String trimmed = value.trim();
        if (FORBIDDEN_DEV_SECRETS.contains(trimmed)) {
            throw new IllegalStateException("非 dev 环境禁止使用本地开发占位密钥: " + envName);
        }
        if (trimmed.toLowerCase(Locale.ROOT).startsWith(EXAMPLE_PLACEHOLDER_PREFIX)) {
            throw new IllegalStateException("非 dev 环境禁止使用示例模板占位密钥: " + envName);
        }
        if (trimmed.length() < MIN_SECRET_LENGTH) {
            throw new IllegalStateException("非 dev 环境密钥长度至少需要 " + MIN_SECRET_LENGTH + " 个字符: " + envName);
        }
    }

    static void validateNoContainerHostRewrite(String rewriteValue) {
        if (rewriteValue != null && !rewriteValue.isBlank()) {
            throw new IllegalStateException(
                    "非 dev 环境禁止设置 WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE（仅限本地开发访问宿主机数据库）");
        }
    }
}

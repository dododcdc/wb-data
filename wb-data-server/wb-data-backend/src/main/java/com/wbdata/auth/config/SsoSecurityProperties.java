package com.wbdata.auth.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Locale;

@Data
@Component
@ConfigurationProperties(prefix = "wbdata.security.sso")
public class SsoSecurityProperties {

    /**
     * 是否允许本地用户名密码登录（数据库未配置时的默认值）。
     * 为避免误配置导致锁死，仅在至少启用 1 个外部认证源时才会禁用本地密码登录。
     */
    private boolean allowLocalLogin = true;

    /**
     * 应急恢复开关（WB_DATA_SSO_FORCE_LOCAL_LOGIN=true）：
     * 无论数据库如何配置，强制开启本地账号密码登录，用于 SSO 误配锁死时的应急恢复。
     */
    private boolean forceLocalLogin = false;

    /**
     * OIDC 一次性 state / nonce / PKCE verifier 有效期（秒）。
     */
    private int stateTtlSeconds = 300;

    private OidcProperties oidc = new OidcProperties();

    @Data
    public static class OidcProperties {
        private boolean enabled = false;
        private String providerId = "oidc";
        private String displayName = "企业单点登录 (OIDC)";
        private String issuerUri = "";
        private String authorizationUri = "";
        private String tokenUri = "";
        private String userinfoUri = "";
        private String jwksUri = "";
        private String clientId = "";
        private String clientSecret = "";
        private String redirectUri = "";
        private String scopes = "openid profile email";
        private String usernameClaim = "preferred_username";
        private String displayNameClaim = "name";
        private String emailClaim = "email";
        private boolean autoLinkByUsername = true;
        private boolean autoCreateUser = false;
        private int connectTimeoutSeconds = 5;
        private int readTimeoutSeconds = 10;
        private long clockSkewSeconds = 60;

        public String normalizedProviderId() {
            if (providerId == null || providerId.isBlank()) {
                return "oidc";
            }
            return providerId.trim().toLowerCase(Locale.ROOT);
        }
    }
}

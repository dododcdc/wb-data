package com.wbdata.auth.sso;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.auth.config.SsoSecurityProperties;
import com.wbdata.auth.dto.AuthProviderConfigRequest;
import com.wbdata.auth.dto.AuthProviderConfigResponse;
import com.wbdata.auth.dto.ExternalAuthProviderResponse;
import com.wbdata.auth.dto.SystemAuthProvidersResponse;
import com.wbdata.auth.entity.WbAuthProviderConfig;
import com.wbdata.auth.entity.WbAuthSettings;
import com.wbdata.auth.enums.AuthProviderProtocol;
import com.wbdata.auth.mapper.WbAuthProviderConfigMapper;
import com.wbdata.auth.mapper.WbAuthSettingsMapper;
import com.wbdata.common.crypto.SecretCryptoService;
import com.wbdata.common.observability.SecurityAuditLogger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.net.http.HttpClient;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.wbdata.auth.sso.OidcHttpSupport.hasText;
import static com.wbdata.auth.sso.OidcHttpSupport.requireHttpUrl;

/**
 * 外部登录认证源配置持久化与动态运行时解析服务。
 * 支持在系统管理界面动态配置飞书、钉钉、企业微信与标准 OIDC，无需重启即时生效；
 * 同时兼容环境变量兜底 OIDC 配置与应急本地登录恢复开关。
 */
@Slf4j
@Service
public class AuthProviderConfigService {

    private static final Pattern PROVIDER_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,31}$");
    private static final Set<String> FEISHU_ALLOWED_KEYS = Set.of("domain");
    private static final Set<String> DINGTALK_ALLOWED_KEYS = Set.of("corpId");
    private static final Set<String> WECOM_ALLOWED_KEYS = Set.of("agentId");
    private static final Set<String> OIDC_ALLOWED_KEYS = Set.of(
            "issuerUri", "authorizationUri", "tokenUri", "userinfoUri", "jwksUri",
            "scopes", "usernameClaim", "displayNameClaim", "emailClaim");

    private final WbAuthProviderConfigMapper providerMapper;
    private final WbAuthSettingsMapper settingsMapper;
    private final SecretCryptoService secretCryptoService;
    private final SsoSecurityProperties properties;
    private final OidcAuthProvider oidcAuthProvider;
    private final List<ExternalAuthProvider> staticProviders;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public AuthProviderConfigService(
            WbAuthProviderConfigMapper providerMapper,
            WbAuthSettingsMapper settingsMapper,
            SecretCryptoService secretCryptoService,
            SsoSecurityProperties properties,
            OidcAuthProvider oidcAuthProvider,
            List<ExternalAuthProvider> staticProviders,
            ObjectMapper objectMapper) {
        this(providerMapper, settingsMapper, secretCryptoService, properties, oidcAuthProvider,
                staticProviders, objectMapper, OidcHttpSupport.newHttpClient(properties));
    }

    AuthProviderConfigService(
            WbAuthProviderConfigMapper providerMapper,
            WbAuthSettingsMapper settingsMapper,
            SecretCryptoService secretCryptoService,
            SsoSecurityProperties properties,
            OidcAuthProvider oidcAuthProvider,
            List<ExternalAuthProvider> staticProviders,
            ObjectMapper objectMapper,
            HttpClient httpClient) {
        this.providerMapper = providerMapper;
        this.settingsMapper = settingsMapper;
        this.secretCryptoService = secretCryptoService;
        this.properties = properties;
        this.oidcAuthProvider = oidcAuthProvider;
        this.staticProviders = staticProviders != null ? List.copyOf(staticProviders) : List.of();
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    public SystemAuthProvidersResponse getAdminOverview() {
        List<WbAuthProviderConfig> rows = listOrderedRows();
        Set<String> dbKeys = collectKeys(rows);
        List<AuthProviderConfigResponse> providerResponses = rows.stream()
                .map(this::toResponse)
                .toList();
        List<ExternalAuthProviderResponse> envFallback = resolveEnvFallbackProviders(dbKeys).stream()
                .map(p -> new ExternalAuthProviderResponse(p.providerId(), p.displayName(), p.protocol()))
                .toList();
        boolean allowLocal = isAllowLocalLoginConfigured();
        boolean forceLocal = properties.isForceLocalLogin();
        boolean hasAnyEnabled = rows.stream().anyMatch(this::isRowRunnable) || !envFallback.isEmpty();
        boolean effectiveLocal = forceLocal || allowLocal || !hasAnyEnabled;
        return new SystemAuthProvidersResponse(allowLocal, forceLocal, effectiveLocal, envFallback, providerResponses);
    }

    @Transactional
    public AuthProviderConfigResponse createProvider(AuthProviderConfigRequest request, Long operatorId) {
        AuthProviderProtocol protocol = requireProtocol(request.protocol());
        String providerKey = normalizeAndValidateProviderKey(request.providerKey(), protocol);
        String displayName = requireDisplayName(request.displayName());
        boolean enabled = Boolean.TRUE.equals(request.enabled());
        int sortOrder = request.sortOrder() != null ? clampSortOrder(request.sortOrder()) : defaultSortOrder(protocol);
        String clientId = trimToNull(request.clientId());
        String clientSecret = trimToNull(request.clientSecret());
        String redirectUri = trimToNull(request.redirectUri());
        Map<String, String> config = sanitizeProtocolConfig(protocol, request.config());

        validateProviderFields(protocol, enabled, clientId, clientSecret != null, redirectUri, config);

        lockGlobalSettingsRow();
        if (!enabled) {
            ensureNotLockingOutLocalLogin(null, providerKey);
        }

        WbAuthProviderConfig existingByKey = providerMapper.selectOne(new LambdaQueryWrapper<WbAuthProviderConfig>()
                .eq(WbAuthProviderConfig::getProviderKey, providerKey)
                .last("LIMIT 1"));
        if (existingByKey != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "认证源标识已存在: " + providerKey);
        }

        WbAuthProviderConfig entity = new WbAuthProviderConfig();
        entity.setProviderKey(providerKey);
        entity.setProtocol(protocol.name());
        entity.setDisplayName(displayName);
        entity.setEnabled(enabled);
        entity.setSortOrder(sortOrder);
        entity.setClientId(clientId);
        entity.setClientSecretEnc(clientSecret != null ? secretCryptoService.encrypt(clientSecret) : null);
        entity.setRedirectUri(redirectUri);
        entity.setConfigJson(writeConfigJson(config));
        entity.setAutoLinkByUsername(request.autoLinkByUsername() == null || request.autoLinkByUsername());
        entity.setAutoCreateUser(Boolean.TRUE.equals(request.autoCreateUser()));
        entity.setCreatedBy(operatorId);
        entity.setUpdatedBy(operatorId);
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        try {
            providerMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "认证源标识已存在: " + providerKey, ex);
        }

        SecurityAuditLogger.record("AUTH_PROVIDER_CREATED", operatorId, providerKey, "SUCCESS",
                "protocol=" + protocol.name() + " enabled=" + enabled);
        return toResponse(entity);
    }

    @Transactional
    public AuthProviderConfigResponse updateProvider(Long id, AuthProviderConfigRequest request, Long operatorId) {
        lockGlobalSettingsRow();
        WbAuthProviderConfig existing = providerMapper.selectById(id);
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "认证源配置不存在");
        }
        AuthProviderProtocol protocol = requireProtocol(request.protocol());
        if (!protocol.name().equalsIgnoreCase(existing.getProtocol())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不允许修改已有认证源的协议类型");
        }
        String displayName = requireDisplayName(request.displayName());
        boolean enabled = Boolean.TRUE.equals(request.enabled());
        int sortOrder = request.sortOrder() != null
                ? clampSortOrder(request.sortOrder())
                : (existing.getSortOrder() != null ? existing.getSortOrder() : defaultSortOrder(protocol));
        String clientId = trimToNull(request.clientId());
        String newSecret = trimToNull(request.clientSecret());
        boolean hasSecret = newSecret != null || hasText(existing.getClientSecretEnc());
        String redirectUri = trimToNull(request.redirectUri());
        Map<String, String> config = sanitizeProtocolConfig(protocol, request.config());

        validateProviderFields(protocol, enabled, clientId, hasSecret, redirectUri, config);

        if (!enabled && Boolean.TRUE.equals(existing.getEnabled())) {
            ensureNotLockingOutLocalLogin(id, null);
        }

        existing.setDisplayName(displayName);
        existing.setEnabled(enabled);
        existing.setSortOrder(sortOrder);
        existing.setClientId(clientId);
        if (newSecret != null) {
            existing.setClientSecretEnc(secretCryptoService.encrypt(newSecret));
        }
        existing.setRedirectUri(redirectUri);
        existing.setConfigJson(writeConfigJson(config));
        existing.setAutoLinkByUsername(request.autoLinkByUsername() == null || request.autoLinkByUsername());
        existing.setAutoCreateUser(Boolean.TRUE.equals(request.autoCreateUser()));
        existing.setUpdatedBy(operatorId);
        existing.setUpdatedAt(LocalDateTime.now());

        providerMapper.updateById(existing);
        SecurityAuditLogger.record("AUTH_PROVIDER_UPDATED", operatorId, existing.getProviderKey(), "SUCCESS",
                "protocol=" + protocol.name() + " enabled=" + enabled + " secretUpdated=" + (newSecret != null));
        return toResponse(existing);
    }

    @Transactional
    public void deleteProvider(Long id, Long operatorId) {
        lockGlobalSettingsRow();
        WbAuthProviderConfig existing = providerMapper.selectById(id);
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "认证源配置不存在");
        }
        if (Boolean.TRUE.equals(existing.getEnabled())) {
            ensureNotLockingOutLocalLogin(id, null);
        }
        providerMapper.deleteById(id);
        SecurityAuditLogger.record("AUTH_PROVIDER_DELETED", operatorId, existing.getProviderKey(), "SUCCESS",
                "protocol=" + existing.getProtocol());
    }

    @Transactional
    public SystemAuthProvidersResponse updateSettings(boolean allowLocalLogin, Long operatorId) {
        WbAuthSettings settings = lockGlobalSettingsRow();
        if (!allowLocalLogin && resolveEnabledProviders().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "请先启用至少一个外部登录方式，再关闭本地账号密码登录，以避免管理员被锁死");
        }
        if (settings == null) {
            settings = new WbAuthSettings();
            settings.setSettingKey(WbAuthSettings.GLOBAL_KEY);
            settings.setAllowLocalLogin(allowLocalLogin);
            settings.setUpdatedBy(operatorId);
            settings.setUpdatedAt(LocalDateTime.now());
            settingsMapper.insert(settings);
        } else {
            settings.setAllowLocalLogin(allowLocalLogin);
            settings.setUpdatedBy(operatorId);
            settings.setUpdatedAt(LocalDateTime.now());
            settingsMapper.updateById(settings);
        }
        SecurityAuditLogger.record("AUTH_SETTINGS_UPDATED", operatorId, WbAuthSettings.GLOBAL_KEY, "SUCCESS",
                "allowLocalLogin=" + allowLocalLogin);
        return getAdminOverview();
    }

    private WbAuthSettings lockGlobalSettingsRow() {
        WbAuthSettings locked = settingsMapper.selectForUpdate(WbAuthSettings.GLOBAL_KEY);
        return locked != null ? locked : settingsMapper.selectById(WbAuthSettings.GLOBAL_KEY);
    }

    public boolean isAllowLocalLoginConfigured() {
        WbAuthSettings settings = settingsMapper.selectById(WbAuthSettings.GLOBAL_KEY);
        if (settings != null && settings.getAllowLocalLogin() != null) {
            return settings.getAllowLocalLogin();
        }
        return properties.isAllowLocalLogin();
    }

    public boolean isLocalLoginEffective() {
        if (properties.isForceLocalLogin()) {
            return true;
        }
        if (isAllowLocalLoginConfigured()) {
            return true;
        }
        return resolveEnabledProviders().isEmpty();
    }

    public List<ExternalAuthProvider> resolveEnabledProviders() {
        List<WbAuthProviderConfig> rows = listOrderedRows();
        Set<String> dbKeys = collectKeys(rows);
        List<ExternalAuthProvider> resolved = new ArrayList<>();
        for (WbAuthProviderConfig row : rows) {
            ExternalAuthProvider provider = toExternalProvider(row);
            if (provider != null && provider.isEnabled()) {
                resolved.add(provider);
            }
        }
        resolved.addAll(resolveEnvFallbackProviders(dbKeys));
        return resolved;
    }

    private List<ExternalAuthProvider> resolveEnvFallbackProviders(Set<String> dbKeys) {
        List<ExternalAuthProvider> fallback = new ArrayList<>();
        for (ExternalAuthProvider provider : staticProviders) {
            if (provider == null || !provider.isEnabled()) {
                continue;
            }
            String key = provider.providerId() == null ? "" : provider.providerId().trim().toLowerCase(Locale.ROOT);
            if (!dbKeys.contains(key)) {
                fallback.add(provider);
            }
        }
        return fallback;
    }

    private void ensureNotLockingOutLocalLogin(Long excludingId, String addedDisabledKey) {
        if (isAllowLocalLoginConfigured()) {
            return;
        }
        List<WbAuthProviderConfig> rows = listOrderedRows();
        Set<String> remainingDbKeys = new LinkedHashSet<>();
        boolean hasOtherEnabledDb = false;
        for (WbAuthProviderConfig row : rows) {
            if (excludingId != null && excludingId.equals(row.getId())) {
                continue;
            }
            if (hasText(row.getProviderKey())) {
                remainingDbKeys.add(row.getProviderKey().trim().toLowerCase(Locale.ROOT));
            }
            if (isRowRunnable(row)) {
                hasOtherEnabledDb = true;
            }
        }
        if (hasText(addedDisabledKey)) {
            remainingDbKeys.add(addedDisabledKey.trim().toLowerCase(Locale.ROOT));
        }
        boolean hasEnvFallback = !resolveEnvFallbackProviders(remainingDbKeys).isEmpty();
        if (!hasOtherEnabledDb && !hasEnvFallback) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "当前已关闭本地账号密码登录，至少需保留一个已启用的外部登录方式");
        }
    }

    private boolean isRowRunnable(WbAuthProviderConfig row) {
        ExternalAuthProvider provider = toExternalProvider(row);
        return provider != null && provider.isEnabled();
    }

    private ExternalAuthProvider toExternalProvider(WbAuthProviderConfig row) {
        if (row == null || !Boolean.TRUE.equals(row.getEnabled())) {
            return null;
        }
        AuthProviderProtocol protocol = AuthProviderProtocol.parse(row.getProtocol());
        if (protocol == null || !hasText(row.getProviderKey())) {
            return null;
        }
        String decryptedSecret = decryptSecretSafely(row.getClientSecretEnc(), row.getProviderKey());
        Map<String, String> config = readConfigJson(row.getConfigJson());
        boolean autoLink = !Boolean.FALSE.equals(row.getAutoLinkByUsername());
        boolean autoCreate = Boolean.TRUE.equals(row.getAutoCreateUser());
        int readTimeout = properties.getOidc().getReadTimeoutSeconds();

        return switch (protocol) {
            case FEISHU -> new FeishuAuthProvider(
                    new FeishuAuthProvider.Config(
                            row.getProviderKey().trim().toLowerCase(Locale.ROOT),
                            row.getDisplayName(),
                            true,
                            row.getClientId(),
                            decryptedSecret,
                            row.getRedirectUri(),
                            config.getOrDefault("domain", FeishuAuthProvider.DOMAIN_FEISHU),
                            autoLink,
                            autoCreate,
                            readTimeout),
                    objectMapper,
                    httpClient);
            case DINGTALK -> new DingTalkAuthProvider(
                    new DingTalkAuthProvider.Config(
                            row.getProviderKey().trim().toLowerCase(Locale.ROOT),
                            row.getDisplayName(),
                            true,
                            row.getClientId(),
                            decryptedSecret,
                            row.getRedirectUri(),
                            config.get("corpId"),
                            autoLink,
                            autoCreate,
                            readTimeout),
                    objectMapper,
                    httpClient);
            case WECOM -> new WeComAuthProvider(
                    new WeComAuthProvider.Config(
                            row.getProviderKey().trim().toLowerCase(Locale.ROOT),
                            row.getDisplayName(),
                            true,
                            row.getClientId(),
                            config.get("agentId"),
                            decryptedSecret,
                            row.getRedirectUri(),
                            autoLink,
                            autoCreate,
                            readTimeout),
                    objectMapper,
                    httpClient);
            case OIDC -> oidcAuthProvider.forRuntimeConfig(new OidcAuthProvider.OidcRuntimeConfig(
                    row.getProviderKey().trim().toLowerCase(Locale.ROOT),
                    row.getDisplayName(),
                    true,
                    config.get("issuerUri"),
                    config.get("authorizationUri"),
                    config.get("tokenUri"),
                    config.get("userinfoUri"),
                    config.get("jwksUri"),
                    row.getClientId(),
                    decryptedSecret,
                    row.getRedirectUri(),
                    config.getOrDefault("scopes", "openid profile email"),
                    config.getOrDefault("usernameClaim", "preferred_username"),
                    config.getOrDefault("displayNameClaim", "name"),
                    config.getOrDefault("emailClaim", "email"),
                    autoLink,
                    autoCreate,
                    readTimeout,
                    properties.getOidc().getClockSkewSeconds()));
        };
    }

    private String decryptSecretSafely(String encrypted, String providerKey) {
        if (!hasText(encrypted)) {
            return null;
        }
        try {
            return secretCryptoService.decryptOrPlaintext(encrypted);
        } catch (Exception ex) {
            log.warn("解密认证源 {} 密钥失败，已跳过该认证源: {}", providerKey, ex.getMessage());
            return null;
        }
    }

    private List<WbAuthProviderConfig> listOrderedRows() {
        List<WbAuthProviderConfig> rows = providerMapper.selectList(new LambdaQueryWrapper<WbAuthProviderConfig>()
                .orderByAsc(WbAuthProviderConfig::getSortOrder)
                .orderByAsc(WbAuthProviderConfig::getId));
        return rows != null ? rows : List.of();
    }

    private static Set<String> collectKeys(List<WbAuthProviderConfig> rows) {
        Set<String> keys = new LinkedHashSet<>();
        for (WbAuthProviderConfig row : rows) {
            if (hasText(row.getProviderKey())) {
                keys.add(row.getProviderKey().trim().toLowerCase(Locale.ROOT));
            }
        }
        return keys;
    }

    private AuthProviderConfigResponse toResponse(WbAuthProviderConfig row) {
        return new AuthProviderConfigResponse(
                row.getId(),
                row.getProviderKey(),
                row.getProtocol(),
                row.getDisplayName(),
                Boolean.TRUE.equals(row.getEnabled()),
                row.getSortOrder() != null ? row.getSortOrder() : 100,
                row.getClientId(),
                hasText(row.getClientSecretEnc()),
                row.getRedirectUri(),
                readConfigJson(row.getConfigJson()),
                !Boolean.FALSE.equals(row.getAutoLinkByUsername()),
                Boolean.TRUE.equals(row.getAutoCreateUser()),
                row.getUpdatedAt()
        );
    }

    private static AuthProviderProtocol requireProtocol(String raw) {
        AuthProviderProtocol protocol = AuthProviderProtocol.parse(raw);
        if (protocol == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "不支持的认证协议类型，仅支持 FEISHU / DINGTALK / WECOM / OIDC");
        }
        return protocol;
    }

    private static String normalizeAndValidateProviderKey(String raw, AuthProviderProtocol protocol) {
        String key = hasText(raw) ? raw.trim().toLowerCase(Locale.ROOT) : protocol.name().toLowerCase(Locale.ROOT);
        if (!PROVIDER_KEY_PATTERN.matcher(key).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "认证源标识须为 2-32 位小写字母、数字、连字符或下划线，且以字母或数字开头");
        }
        return key;
    }

    private static String requireDisplayName(String raw) {
        if (!hasText(raw)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写登录页展示名称");
        }
        return raw.trim();
    }

    private static int clampSortOrder(int value) {
        return Math.max(0, Math.min(9999, value));
    }

    private static int defaultSortOrder(AuthProviderProtocol protocol) {
        return switch (protocol) {
            case FEISHU -> 10;
            case DINGTALK -> 20;
            case WECOM -> 30;
            case OIDC -> 40;
        };
    }

    private static Map<String, String> sanitizeProtocolConfig(AuthProviderProtocol protocol, Map<String, String> raw) {
        Set<String> allowed = switch (protocol) {
            case FEISHU -> FEISHU_ALLOWED_KEYS;
            case DINGTALK -> DINGTALK_ALLOWED_KEYS;
            case WECOM -> WECOM_ALLOWED_KEYS;
            case OIDC -> OIDC_ALLOWED_KEYS;
        };
        Map<String, String> sanitized = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, String> entry : raw.entrySet()) {
                if (entry.getKey() == null || !allowed.contains(entry.getKey())) {
                    continue;
                }
                String value = trimToNull(entry.getValue());
                if (value != null) {
                    sanitized.put(entry.getKey(), value);
                }
            }
        }
        if (protocol == AuthProviderProtocol.FEISHU) {
            String domain = sanitized.getOrDefault("domain", FeishuAuthProvider.DOMAIN_FEISHU).toLowerCase(Locale.ROOT);
            if (!FeishuAuthProvider.DOMAIN_FEISHU.equals(domain) && !FeishuAuthProvider.DOMAIN_LARK.equals(domain)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "飞书服务区域仅支持 feishu 或 lark");
            }
            sanitized.put("domain", domain);
        }
        return sanitized;
    }

    private static void validateProviderFields(
            AuthProviderProtocol protocol,
            boolean enabled,
            String clientId,
            boolean hasSecret,
            String redirectUri,
            Map<String, String> config) {
        if (hasText(redirectUri)) {
            requireHttpUrl(redirectUri, "回调地址");
        }
        if (protocol == AuthProviderProtocol.OIDC) {
            validateOptionalUrl(config.get("issuerUri"), "OIDC Issuer URI");
            validateOptionalUrl(config.get("authorizationUri"), "OIDC Authorization Endpoint");
            validateOptionalUrl(config.get("tokenUri"), "OIDC Token Endpoint");
            validateOptionalUrl(config.get("userinfoUri"), "OIDC UserInfo Endpoint");
            validateOptionalUrl(config.get("jwksUri"), "OIDC JWKS URI");
        }
        if (!enabled) {
            return;
        }
        if (!hasText(clientId)) {
            String label = protocol == AuthProviderProtocol.WECOM ? "企业 ID (Corp ID)" : "App ID / Client ID";
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "启用认证源前请填写 " + label);
        }
        if (!hasText(redirectUri)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "启用认证源前请填写回调地址 (Redirect URI)");
        }
        if (protocol != AuthProviderProtocol.OIDC && !hasSecret) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "启用认证源前请填写应用密钥 (App Secret)");
        }
        if (protocol == AuthProviderProtocol.WECOM && !hasText(config.get("agentId"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "启用企业微信登录前请填写应用 AgentId");
        }
        if (protocol == AuthProviderProtocol.OIDC && !hasText(config.get("issuerUri"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "启用 OIDC 登录前请填写 Issuer URI");
        }
    }

    private static void validateOptionalUrl(String url, String label) {
        if (hasText(url)) {
            requireHttpUrl(url, label);
        }
    }

    private String writeConfigJson(Map<String, String> config) {
        if (config == null || config.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(config);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化认证源扩展配置失败", ex);
        }
    }

    private Map<String, String> readConfigJson(String json) {
        if (!hasText(json)) {
            return Collections.emptyMap();
        }
        try {
            Map<String, String> parsed = objectMapper.readValue(json, new TypeReference<>() {
            });
            return parsed != null ? parsed : Collections.emptyMap();
        } catch (Exception ex) {
            log.warn("解析认证源 config_json 失败: {}", ex.getMessage());
            return Collections.emptyMap();
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

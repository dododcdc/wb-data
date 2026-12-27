package com.wbdata.git.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.common.crypto.SecretCryptoService;
import com.wbdata.git.entity.WbGitConfig;
import com.wbdata.git.mapper.WbGitConfigMapper;
import com.wbdata.git.service.provider.GitHubRemoteProvider;
import com.wbdata.git.service.provider.GitLabRemoteProvider;
import com.wbdata.git.service.provider.GitRemoteProvider;
import com.wbdata.git.service.provider.GiteaCompatibleRemoteProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class GitConfigService {

    private static final Set<String> SUPPORTED_PROVIDERS = Set.of(
            "github", "gitlab", "codeberg", "forgejo", "gitea"
    );

    private final WbGitConfigMapper gitConfigMapper;
    private final GitHubRemoteProvider githubProvider;
    private final GitLabRemoteProvider gitlabProvider;
    private final SecretCryptoService secretCryptoService;

    /** 内存缓存当前 provider 实例，按 groupId 区分 */
    private final Map<Long, GitRemoteProvider> currentProviderCache = new ConcurrentHashMap<>();

    /**
     * 获取指定项目组的 provider
     */
    public GitRemoteProvider getProvider(Long groupId) {
        WbGitConfig config = loadConfig(groupId);
        if (config == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 推送未配置，请先在项目组设置中配置");
        }
        return resolveProvider(config);
    }

    /**
     * 快速获取 provider，不抛异常
     */
    public GitRemoteProvider getProviderIfConfigured(Long groupId) {
        WbGitConfig config = loadConfig(groupId);
        if (config == null) {
            return null;
        }
        return resolveProvider(config);
    }

    /**
     * 验证配置是否已保存
     */
    public boolean isConfigured(Long groupId) {
        return loadConfig(groupId) != null;
    }

    public WbGitConfig requireDecryptedConfig(Long groupId) {
        WbGitConfig config = loadConfig(groupId);
        if (config == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 推送未配置，请先在项目组设置中配置");
        }
        return config;
    }

    public WbGitConfig getDecryptedConfigIfConfigured(Long groupId) {
        return loadConfig(groupId);
    }

    /**
     * 获取当前配置（token 脱敏返回）
     */
    public WbGitConfig getConfig(Long groupId) {
        WbGitConfig config = loadConfig(groupId);
        if (config == null) {
            return null;
        }
        if (config.getToken() != null && !config.getToken().isEmpty()) {
            config.setToken(maskToken(config.getToken()));
        }
        return config;
    }

    /**
     * 获取当前配置版本（用于检测切换）
     */
    public String getConfigVersion(Long groupId) {
        WbGitConfig config = loadConfig(groupId);
        if (config == null) {
            return null;
        }
        return config.getProvider() + ":" + config.getBaseUrl();
    }

    /**
     * 保存配置，token 为空时保留原值（并将历史弱加密 token 自动升级为 enc:v1:）
     */
    public void saveConfig(Long groupId, String provider, String username, String token, String baseUrl, Long operatorId) {
        WbGitConfig existing = gitConfigMapper.selectOne(new LambdaQueryWrapper<WbGitConfig>()
                .eq(WbGitConfig::getProjectGroupId, groupId));

        String normalizedProvider = normalizeProvider(provider);
        String normalizedBaseUrl = normalizeBaseUrl(normalizedProvider, baseUrl);

        WbGitConfig config = new WbGitConfig();
        config.setProjectGroupId(groupId);
        config.setProvider(normalizedProvider);
        config.setUsername(username);
        if (token != null && !token.isBlank()) {
            config.setToken(secretCryptoService.encrypt(token));
        } else if (existing != null && existing.getToken() != null && !existing.getToken().isBlank()) {
            String existingToken = existing.getToken();
            config.setToken(secretCryptoService.isEncrypted(existingToken)
                    ? existingToken
                    : secretCryptoService.encrypt(secretCryptoService.decryptGitToken(existingToken)));
        }
        config.setBaseUrl(normalizedBaseUrl);
        config.setUpdatedBy(operatorId);

        if (existing == null) {
            gitConfigMapper.insert(config);
        } else {
            config.setId(existing.getId());
            gitConfigMapper.updateById(config);
        }
        // 清除缓存
        currentProviderCache.remove(groupId);
    }

    /**
     * 删除配置
     */
    public void deleteConfig(Long groupId) {
        WbGitConfig existing = loadConfig(groupId);
        if (existing != null) {
            gitConfigMapper.deleteById(existing.getId());
            currentProviderCache.remove(groupId);
        }
    }

    /**
     * 测试连接
     */
    public String testConnection(String provider, String username, String token, String baseUrl) {
        String normalizedProvider = normalizeProvider(provider);
        GitRemoteProvider p = createProviderInstance(
                normalizedProvider, username, token, normalizeBaseUrl(normalizedProvider, baseUrl));
        p.validateToken();
        return "连接成功";
    }

    private WbGitConfig loadConfig(Long groupId) {
        WbGitConfig stored = gitConfigMapper.selectOne(new LambdaQueryWrapper<WbGitConfig>()
                .eq(WbGitConfig::getProjectGroupId, groupId));
        if (stored == null) {
            return null;
        }
        // 同一 SqlSession（含一级缓存）内可能多次读取同一实体，原地改 token 会导致二次解密
        WbGitConfig config = new WbGitConfig();
        config.setId(stored.getId());
        config.setProjectGroupId(stored.getProjectGroupId());
        config.setProvider(stored.getProvider());
        config.setUsername(stored.getUsername());
        config.setBaseUrl(stored.getBaseUrl());
        config.setUpdatedBy(stored.getUpdatedBy());
        config.setUpdatedAt(stored.getUpdatedAt());
        config.setToken(stored.getToken() != null ? secretCryptoService.decryptGitToken(stored.getToken()) : null);
        return config;
    }

    private GitRemoteProvider resolveProvider(WbGitConfig config) {
        Long groupId = config.getProjectGroupId();
        if (currentProviderCache.containsKey(groupId)) {
            return currentProviderCache.get(groupId);
        }
        GitRemoteProvider provider = createProviderInstance(
                config.getProvider(),
                config.getUsername(),
                config.getToken(),
                config.getBaseUrl()
        );
        currentProviderCache.put(groupId, provider);
        return provider;
    }

    private GitRemoteProvider createProviderInstance(String provider, String username, String token, String baseUrl) {
        String normalizedProvider = normalizeProvider(provider);
        String normalizedBaseUrl = normalizeBaseUrl(normalizedProvider, baseUrl);
        return switch (normalizedProvider) {
            case "github" -> {
                GitHubRemoteProvider p = new GitHubRemoteProvider(new com.fasterxml.jackson.databind.ObjectMapper());
                p.init(username, token, normalizedBaseUrl);
                yield p;
            }
            case "gitlab" -> {
                GitLabRemoteProvider p = new GitLabRemoteProvider(new com.fasterxml.jackson.databind.ObjectMapper());
                p.init(username, token, normalizedBaseUrl);
                yield p;
            }
            case "codeberg", "forgejo", "gitea" ->
                    new GiteaCompatibleRemoteProvider(normalizedProvider, username, token, normalizedBaseUrl);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的 provider: " + provider);
        };
    }

    private String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的 provider: " + provider);
        }
        String normalized = provider.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_PROVIDERS.contains(normalized)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的 provider: " + provider);
        }
        return normalized;
    }

    private String normalizeBaseUrl(String provider, String baseUrl) {
        String normalized = baseUrl == null ? "" : baseUrl.trim().replaceFirst("/+$", "");
        if (normalized.isBlank()) {
            return switch (provider) {
                case "github" -> "https://github.com";
                case "gitlab" -> "https://gitlab.com";
                case "codeberg" -> "https://codeberg.org";
                case "forgejo", "gitea" -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写实例地址");
                default -> "";
            };
        }
        try {
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || host == null || host.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "实例地址必须以 http:// 或 https:// 开头");
            }
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "实例地址必须以 http:// 或 https:// 开头", ex);
        }
        return normalized;
    }

    public static String maskToken(String token) {
        if (token == null || token.isEmpty()) {
            return "****";
        }
        if (token.codePointCount(0, token.length()) <= 4) {
            return "****";
        }
        int endIndex = token.offsetByCodePoints(0, 4);
        return token.substring(0, endIndex) + "****";
    }
}

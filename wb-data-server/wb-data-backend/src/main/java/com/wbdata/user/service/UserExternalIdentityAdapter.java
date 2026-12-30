package com.wbdata.user.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.auth.service.AuthUserAccountPort;
import com.wbdata.auth.sso.ExternalIdentity;
import com.wbdata.auth.sso.UserExternalIdentityPort;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.entity.WbUserIdentity;
import com.wbdata.user.mapper.WbUserIdentityMapper;
import com.wbdata.user.mapper.WbUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 外部身份绑定与按需开通用户适配器。
 */
@Service
@RequiredArgsConstructor
public class UserExternalIdentityAdapter implements UserExternalIdentityPort {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int MAX_USERNAME_LENGTH = 64;
    private static final int MAX_DISPLAY_NAME_LENGTH = 64;
    private static final Pattern STRICT_USERNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9._@-]{1,64}$");

    private final WbUserMapper userMapper;
    private final WbUserIdentityMapper identityMapper;
    private final PasswordEncoder passwordEncoder;

    @Override
    @Transactional
    public ResolutionResult resolveOrProvision(ExternalIdentity identity, ProvisioningPolicy policy) {
        String provider = normalizeProvider(identity.providerId());
        String subject = identity.externalSubject().trim();

        WbUserIdentity existingLink = findByProviderAndSubject(provider, subject);
        if (existingLink != null) {
            return resolveExistingLink(existingLink, provider, identity);
        }

        // 自动按用户名绑定要求原始 username（或已验证 email）完全符合合法字符集，避免字符剥离导致冒名匹配
        String exactLinkUsername = resolveExactLinkUsername(identity);
        if (policy.autoLinkByUsername() && exactLinkUsername != null) {
            WbUser existingUser = userMapper.selectOne(new LambdaQueryWrapper<WbUser>()
                    .eq(WbUser::getUsername, exactLinkUsername)
                    .last("LIMIT 1"));
            if (existingUser != null) {
                WbUser lockedUser = userMapper.selectForUpdate(existingUser.getId());
                WbUser effectiveUser = lockedUser != null ? lockedUser : existingUser;
                if (!"ACTIVE".equalsIgnoreCase(effectiveUser.getStatus())) {
                    return new ResolutionResult(ResolutionOutcome.ACCOUNT_DISABLED, null,
                            "username=" + effectiveUser.getUsername());
                }
                WbUserIdentity userExistingProviderLink = identityMapper.selectOne(new LambdaQueryWrapper<WbUserIdentity>()
                        .eq(WbUserIdentity::getProvider, provider)
                        .eq(WbUserIdentity::getUserId, effectiveUser.getId())
                        .last("LIMIT 1"));
                if (userExistingProviderLink != null) {
                    if (subject.equals(userExistingProviderLink.getExternalSubject())) {
                        return resolveExistingLink(userExistingProviderLink, provider, identity);
                    }
                    return new ResolutionResult(ResolutionOutcome.SUBJECT_CONFLICT, null,
                            "username=" + effectiveUser.getUsername() + " provider=" + provider);
                }
                try {
                    insertIdentityLink(effectiveUser.getId(), provider, subject, identity);
                } catch (DuplicateKeyException dup) {
                    return handleConcurrentIdentityInsert(provider, subject, effectiveUser.getUsername(), identity);
                }
                touchLastLogin(effectiveUser.getId());
                return new ResolutionResult(
                        ResolutionOutcome.LINKED_BY_USERNAME,
                        UserAuthAccountAdapter.toAuthUserAccount(effectiveUser),
                        "provider=" + provider + " username=" + effectiveUser.getUsername());
            }
        }

        if (!policy.autoCreateUser()) {
            return new ResolutionResult(ResolutionOutcome.USER_NOT_PROVISIONED, null,
                    "provider=" + provider + " candidate=" + (exactLinkUsername != null ? exactLinkUsername : "-"));
        }

        String preferredForProvision = sanitizeUsernameCandidate(
                identity.username() != null ? identity.username()
                        : (identity.emailVerified() ? identity.email() : null));
        String allocatedUsername = allocateUniqueUsername(provider, subject, preferredForProvision);
        String displayName = resolveDisplayName(identity, allocatedUsername);

        WbUser created = new WbUser();
        created.setUsername(allocatedUsername);
        created.setPasswordHash(passwordEncoder.encode(generateRandomPassword()));
        created.setDisplayName(displayName);
        created.setSystemRole("USER");
        created.setStatus("ACTIVE");
        created.setMustChangePassword(false);
        created.setLastLoginAt(LocalDateTime.now());
        try {
            userMapper.insert(created);
            insertIdentityLink(created.getId(), provider, subject, identity);
        } catch (DuplicateKeyException dup) {
            return handleConcurrentIdentityInsert(provider, subject, allocatedUsername, identity);
        }

        AuthUserAccountPort.AuthUserAccount account = UserAuthAccountAdapter.toAuthUserAccount(created);
        return new ResolutionResult(
                ResolutionOutcome.PROVISIONED_NEW_USER,
                account,
                "provider=" + provider + " username=" + allocatedUsername);
    }

    private ResolutionResult resolveExistingLink(WbUserIdentity existingLink, String provider, ExternalIdentity identity) {
        WbUser user = userMapper.selectById(existingLink.getUserId());
        if (user == null || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            return new ResolutionResult(ResolutionOutcome.ACCOUNT_DISABLED, null,
                    "linkedUserId=" + existingLink.getUserId());
        }
        refreshLinkSnapshot(existingLink, identity);
        touchLastLogin(user.getId());
        return new ResolutionResult(
                ResolutionOutcome.EXISTING_LINK,
                UserAuthAccountAdapter.toAuthUserAccount(user),
                "provider=" + provider);
    }

    private ResolutionResult handleConcurrentIdentityInsert(
            String provider,
            String subject,
            String username,
            ExternalIdentity identity) {
        WbUserIdentity winner = findByProviderAndSubject(provider, subject);
        if (winner != null) {
            return resolveExistingLink(winner, provider, identity);
        }
        return new ResolutionResult(ResolutionOutcome.SUBJECT_CONFLICT, null,
                "username=" + username + " provider=" + provider + " reason=concurrent_conflict");
    }

    private WbUserIdentity findByProviderAndSubject(String provider, String subject) {
        return identityMapper.selectOne(new LambdaQueryWrapper<WbUserIdentity>()
                .eq(WbUserIdentity::getProvider, provider)
                .eq(WbUserIdentity::getExternalSubject, subject)
                .last("LIMIT 1"));
    }

    static String resolveExactLinkUsername(ExternalIdentity identity) {
        if (identity == null) {
            return null;
        }
        String raw = identity.username();
        if ((raw == null || raw.isBlank()) && identity.emailVerified()) {
            raw = identity.email();
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return STRICT_USERNAME_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    private void insertIdentityLink(Long userId, String provider, String subject, ExternalIdentity identity) {
        WbUserIdentity link = new WbUserIdentity();
        link.setUserId(userId);
        link.setProvider(provider);
        link.setExternalSubject(subject);
        link.setExternalUsername(truncate(identity.username() != null ? identity.username() : identity.email(), 128));
        link.setExternalDisplayName(truncate(identity.displayName(), 128));
        identityMapper.insert(link);
    }

    private void refreshLinkSnapshot(WbUserIdentity existingLink, ExternalIdentity identity) {
        String latestUsername = truncate(identity.username() != null ? identity.username() : identity.email(), 128);
        String latestDisplayName = truncate(identity.displayName(), 128);
        if (equalsNullable(existingLink.getExternalUsername(), latestUsername)
                && equalsNullable(existingLink.getExternalDisplayName(), latestDisplayName)) {
            return;
        }
        WbUserIdentity update = new WbUserIdentity();
        update.setId(existingLink.getId());
        update.setExternalUsername(latestUsername);
        update.setExternalDisplayName(latestDisplayName);
        identityMapper.updateById(update);
    }

    private void touchLastLogin(Long userId) {
        WbUser update = new WbUser();
        update.setId(userId);
        update.setLastLoginAt(LocalDateTime.now());
        userMapper.updateById(update);
    }

    private String allocateUniqueUsername(String provider, String subject, String preferredUsername) {
        String base = preferredUsername != null ? preferredUsername : ("sso_" + shortHash(provider + ":" + subject));
        if (base.length() > MAX_USERNAME_LENGTH) {
            base = base.substring(0, MAX_USERNAME_LENGTH);
        }
        if (isUsernameAvailable(base)) {
            return base;
        }
        String suffix = "_" + shortHash(provider + ":" + subject);
        String prefix = base.length() + suffix.length() > MAX_USERNAME_LENGTH
                ? base.substring(0, MAX_USERNAME_LENGTH - suffix.length())
                : base;
        String withHash = prefix + suffix;
        if (isUsernameAvailable(withHash)) {
            return withHash;
        }
        for (int i = 2; i <= 99; i++) {
            String numberedSuffix = "_" + i;
            String candidate = (withHash.length() + numberedSuffix.length() > MAX_USERNAME_LENGTH
                    ? withHash.substring(0, MAX_USERNAME_LENGTH - numberedSuffix.length())
                    : withHash) + numberedSuffix;
            if (isUsernameAvailable(candidate)) {
                return candidate;
            }
        }
        return "sso_" + shortHash(provider + ":" + subject + ":" + System.nanoTime());
    }

    private boolean isUsernameAvailable(String username) {
        Long count = userMapper.selectCount(new LambdaQueryWrapper<WbUser>()
                .eq(WbUser::getUsername, username));
        return count == null || count == 0L;
    }

    static String sanitizeUsernameCandidate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.' || c == '@') {
                sb.append(c);
            }
        }
        if (sb.isEmpty()) {
            return null;
        }
        return sb.length() > MAX_USERNAME_LENGTH ? sb.substring(0, MAX_USERNAME_LENGTH) : sb.toString();
    }

    private static String resolveDisplayName(ExternalIdentity identity, String fallbackUsername) {
        if (identity.displayName() != null && !identity.displayName().isBlank()) {
            return truncate(identity.displayName().trim(), MAX_DISPLAY_NAME_LENGTH);
        }
        return truncate(fallbackUsername, MAX_DISPLAY_NAME_LENGTH);
    }

    private static String generateRandomPassword() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 5);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String normalizeProvider(String provider) {
        return provider == null ? "oidc" : provider.trim().toLowerCase(Locale.ROOT);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static boolean equalsNullable(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}

package com.wbdata.auth.service;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * auth 域对用户账号认证信息的窄端口，由 user 包的适配器实现。
 */
public interface AuthUserAccountPort {

    record AuthUserAccount(
            Long id,
            String username,
            String displayName,
            String passwordHash,
            String systemRole,
            String status,
            long authVersion,
            boolean mustChangePassword
    ) {
        public AuthUserAccount(
                Long id,
                String username,
                String displayName,
                String passwordHash,
                String systemRole,
                String status,
                long authVersion) {
            this(id, username, displayName, passwordHash, systemRole, status, authVersion, false);
        }
    }

    enum PasswordChangeStatus {
        UPDATED,
        ACCOUNT_UNAVAILABLE,
        WRONG_CURRENT_PASSWORD,
        SAME_AS_CURRENT
    }

    record PasswordChangeResult(PasswordChangeStatus status, AuthUserAccount updatedAccount) {
        public static PasswordChangeResult updated(AuthUserAccount account) {
            return new PasswordChangeResult(PasswordChangeStatus.UPDATED, account);
        }

        public static PasswordChangeResult failed(PasswordChangeStatus status) {
            return new PasswordChangeResult(status, null);
        }
    }

    Optional<AuthUserAccount> findByUsername(String username);

    Optional<AuthUserAccount> findById(Long userId);

    void updateLastLoginAt(Long userId, LocalDateTime lastLoginAt);

    /**
     * 在数据库行锁事务内原子校验当前密码、新旧密码差异并更新密文与 auth_version，消除并发改密 TOCTOU。
     */
    PasswordChangeResult changePasswordIfVerified(
            Long userId,
            Predicate<String> currentPasswordMatches,
            Predicate<String> sameAsCurrent,
            Supplier<String> encodedNewPasswordSupplier);
}

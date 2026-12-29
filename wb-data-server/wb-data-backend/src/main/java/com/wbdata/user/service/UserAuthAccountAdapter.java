package com.wbdata.user.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.auth.service.AuthUserAccountPort;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * auth 域用户账号端口的适配器：将认证查询、登录时间更新与行锁内改密委托给 {@link WbUserMapper}。
 */
@Service
@RequiredArgsConstructor
public class UserAuthAccountAdapter implements AuthUserAccountPort {

    private final WbUserMapper userMapper;

    @Override
    public Optional<AuthUserAccount> findByUsername(String username) {
        WbUser user = userMapper.selectOne(new LambdaQueryWrapper<WbUser>()
                .eq(WbUser::getUsername, username)
                .last("LIMIT 1"));
        return Optional.ofNullable(user).map(UserAuthAccountAdapter::toAuthUserAccount);
    }

    @Override
    public Optional<AuthUserAccount> findById(Long userId) {
        return Optional.ofNullable(userMapper.selectById(userId))
                .map(UserAuthAccountAdapter::toAuthUserAccount);
    }

    @Override
    public void updateLastLoginAt(Long userId, LocalDateTime lastLoginAt) {
        WbUser update = new WbUser();
        update.setId(userId);
        update.setLastLoginAt(lastLoginAt);
        userMapper.updateById(update);
    }

    @Override
    @Transactional
    public PasswordChangeResult changePasswordIfVerified(
            Long userId,
            Predicate<String> currentPasswordMatches,
            Predicate<String> sameAsCurrent,
            Supplier<String> encodedNewPasswordSupplier) {
        WbUser existing = userMapper.selectForUpdate(userId);
        if (existing == null || !"ACTIVE".equalsIgnoreCase(existing.getStatus())) {
            return PasswordChangeResult.failed(PasswordChangeStatus.ACCOUNT_UNAVAILABLE);
        }
        if (!currentPasswordMatches.test(existing.getPasswordHash())) {
            return PasswordChangeResult.failed(PasswordChangeStatus.WRONG_CURRENT_PASSWORD);
        }
        if (sameAsCurrent.test(existing.getPasswordHash())) {
            return PasswordChangeResult.failed(PasswordChangeStatus.SAME_AS_CURRENT);
        }

        WbUser update = new WbUser();
        update.setId(userId);
        update.setPasswordHash(encodedNewPasswordSupplier.get());
        update.setMustChangePassword(false);
        update.setUpdatedBy(userId);
        userMapper.updateById(update);
        userMapper.incrementAuthVersion(userId);
        WbUser refreshed = userMapper.selectById(userId);
        return PasswordChangeResult.updated(toAuthUserAccount(refreshed != null ? refreshed : existing));
    }

    public static AuthUserAccount toAuthUserAccount(WbUser user) {
        long version = user.getAuthVersion() == null ? 0L : user.getAuthVersion();
        return new AuthUserAccount(
                user.getId(),
                user.getUsername(),
                user.getDisplayName(),
                user.getPasswordHash(),
                user.getSystemRole(),
                user.getStatus(),
                version,
                Boolean.TRUE.equals(user.getMustChangePassword())
        );
    }
}

package com.wbdata.user.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.auth.service.AuthUserAccountPort;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserAuthAccountAdapterTest {

    private final WbUserMapper userMapper = mock(WbUserMapper.class);
    private final UserAuthAccountAdapter adapter = new UserAuthAccountAdapter(userMapper);

    @Test
    void findByUsernameAndFindByIdMapNullableAuthVersionSafely() {
        WbUser user = new WbUser();
        user.setId(7L);
        user.setUsername("alice");
        user.setDisplayName("Alice");
        user.setPasswordHash("bcrypt-hash");
        user.setSystemRole("USER");
        user.setStatus("ACTIVE");
        user.setAuthVersion(null);
        when(userMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(user);
        when(userMapper.selectById(7L)).thenReturn(user);

        AuthUserAccountPort.AuthUserAccount byName = adapter.findByUsername("alice").orElseThrow();
        AuthUserAccountPort.AuthUserAccount byId = adapter.findById(7L).orElseThrow();

        assertThat(byName).isEqualTo(new AuthUserAccountPort.AuthUserAccount(
                7L, "alice", "Alice", "bcrypt-hash", "USER", "ACTIVE", 0L));
        assertThat(byId).isEqualTo(byName);
    }

    @Test
    void findMissingUserReturnsEmpty() {
        when(userMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);
        when(userMapper.selectById(99L)).thenReturn(null);

        assertThat(adapter.findByUsername("missing")).isEmpty();
        assertThat(adapter.findById(99L)).isEmpty();
    }

    @Test
    void updateLastLoginAtUpdatesOnlyIdAndTimestamp() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 22, 20, 0);

        adapter.updateLastLoginAt(7L, now);

        ArgumentCaptor<WbUser> captor = ArgumentCaptor.forClass(WbUser.class);
        verify(userMapper).updateById(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(7L);
        assertThat(captor.getValue().getLastLoginAt()).isEqualTo(now);
        assertThat(captor.getValue().getUsername()).isNull();
    }

    @Test
    void changePasswordIfVerifiedAcquiresRowLockVerifiesAndBumpsAuthVersion() {
        WbUser locked = new WbUser();
        locked.setId(7L);
        locked.setUsername("alice");
        locked.setDisplayName("Alice");
        locked.setPasswordHash("old-hash");
        locked.setSystemRole("USER");
        locked.setStatus("ACTIVE");
        locked.setAuthVersion(2L);

        WbUser refreshed = new WbUser();
        refreshed.setId(7L);
        refreshed.setUsername("alice");
        refreshed.setDisplayName("Alice");
        refreshed.setPasswordHash("new-hash");
        refreshed.setSystemRole("USER");
        refreshed.setStatus("ACTIVE");
        refreshed.setAuthVersion(3L);

        when(userMapper.selectForUpdate(7L)).thenReturn(locked);
        when(userMapper.selectById(7L)).thenReturn(refreshed);

        AuthUserAccountPort.PasswordChangeResult result = adapter.changePasswordIfVerified(
                7L,
                hash -> "old-hash".equals(hash),
                hash -> false,
                () -> "new-hash");

        assertThat(result.status()).isEqualTo(AuthUserAccountPort.PasswordChangeStatus.UPDATED);
        assertThat(result.updatedAccount().authVersion()).isEqualTo(3L);
        verify(userMapper).selectForUpdate(7L);
        verify(userMapper).incrementAuthVersion(7L);

        ArgumentCaptor<WbUser> updateCaptor = ArgumentCaptor.forClass(WbUser.class);
        verify(userMapper).updateById(updateCaptor.capture());
        assertThat(updateCaptor.getValue().getPasswordHash()).isEqualTo("new-hash");
        assertThat(updateCaptor.getValue().getMustChangePassword()).isFalse();
        assertThat(updateCaptor.getValue().getUpdatedBy()).isEqualTo(7L);
    }

    @Test
    void changePasswordIfVerifiedRejectsDisabledWrongOrSamePasswordWithoutWriting() {
        WbUser disabled = new WbUser();
        disabled.setId(7L);
        disabled.setStatus("DISABLED");
        when(userMapper.selectForUpdate(7L)).thenReturn(disabled);

        assertThat(adapter.changePasswordIfVerified(7L, h -> true, h -> false, () -> "x").status())
                .isEqualTo(AuthUserAccountPort.PasswordChangeStatus.ACCOUNT_UNAVAILABLE);

        WbUser active = new WbUser();
        active.setId(8L);
        active.setStatus("ACTIVE");
        active.setPasswordHash("old-hash");
        when(userMapper.selectForUpdate(8L)).thenReturn(active);

        assertThat(adapter.changePasswordIfVerified(8L, h -> false, h -> false, () -> "x").status())
                .isEqualTo(AuthUserAccountPort.PasswordChangeStatus.WRONG_CURRENT_PASSWORD);
        assertThat(adapter.changePasswordIfVerified(8L, h -> true, h -> true, () -> "x").status())
                .isEqualTo(AuthUserAccountPort.PasswordChangeStatus.SAME_AS_CURRENT);
        org.mockito.Mockito.verify(userMapper, org.mockito.Mockito.never()).updateById(any(WbUser.class));
        org.mockito.Mockito.verify(userMapper, org.mockito.Mockito.never()).incrementAuthVersion(any());
    }
}

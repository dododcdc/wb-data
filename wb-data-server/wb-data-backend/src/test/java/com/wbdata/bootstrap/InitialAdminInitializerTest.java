package com.wbdata.bootstrap;

import com.wbdata.user.entity.WbUser;
import com.wbdata.user.mapper.WbUserMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class InitialAdminInitializerTest {

    @Test
    void createsInitialAdminWithMustChangePasswordWhenEnabled() {
        WbUserMapper userMapper = mock(WbUserMapper.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(encoder.encode("TempPass123!")).thenReturn("encoded-hash");

        InitialAdminInitializer initializer = new InitialAdminInitializer(userMapper, encoder);
        ReflectionTestUtils.setField(initializer, "initAdminUsername", "admin");
        ReflectionTestUtils.setField(initializer, "initAdminPassword", "TempPass123!");
        ReflectionTestUtils.setField(initializer, "forceInitialAdminPasswordChange", true);

        initializer.run(new DefaultApplicationArguments());

        ArgumentCaptor<WbUser> captor = ArgumentCaptor.forClass(WbUser.class);
        verify(userMapper).insert(captor.capture());
        WbUser inserted = captor.getValue();
        assertThat(inserted.getUsername()).isEqualTo("admin");
        assertThat(inserted.getPasswordHash()).isEqualTo("encoded-hash");
        assertThat(inserted.getSystemRole()).isEqualTo("SYSTEM_ADMIN");
        assertThat(inserted.getStatus()).isEqualTo("ACTIVE");
        assertThat(inserted.getMustChangePassword()).isTrue();
    }

    @Test
    void respectsForceInitialAdminPasswordChangeFalseInDev() {
        WbUserMapper userMapper = mock(WbUserMapper.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(encoder.encode("admin123")).thenReturn("encoded-dev");

        InitialAdminInitializer initializer = new InitialAdminInitializer(userMapper, encoder);
        ReflectionTestUtils.setField(initializer, "initAdminUsername", "admin");
        ReflectionTestUtils.setField(initializer, "initAdminPassword", "admin123");
        ReflectionTestUtils.setField(initializer, "forceInitialAdminPasswordChange", false);

        initializer.run(new DefaultApplicationArguments());

        ArgumentCaptor<WbUser> captor = ArgumentCaptor.forClass(WbUser.class);
        verify(userMapper).insert(captor.capture());
        assertThat(captor.getValue().getMustChangePassword()).isFalse();
    }

    @Test
    void skipsInitializationWhenUsersAlreadyExist() {
        WbUserMapper userMapper = mock(WbUserMapper.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(userMapper.selectCount(any())).thenReturn(3L);

        InitialAdminInitializer initializer = new InitialAdminInitializer(userMapper, encoder);
        ReflectionTestUtils.setField(initializer, "initAdminUsername", "admin");
        ReflectionTestUtils.setField(initializer, "initAdminPassword", "TempPass123!");

        initializer.run(new DefaultApplicationArguments());

        verify(userMapper, never()).insert(any(WbUser.class));
        verifyNoInteractions(encoder);
    }
}

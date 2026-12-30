package com.wbdata.user.service;

import com.wbdata.auth.sso.ExternalIdentity;
import com.wbdata.auth.sso.UserExternalIdentityPort;
import com.wbdata.user.entity.WbUser;
import com.wbdata.user.entity.WbUserIdentity;
import com.wbdata.user.mapper.WbUserIdentityMapper;
import com.wbdata.user.mapper.WbUserMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class UserExternalIdentityAdapterTest {

    private static final UserExternalIdentityPort.ProvisioningPolicy LINK_ONLY =
            new UserExternalIdentityPort.ProvisioningPolicy(true, false);
    private static final UserExternalIdentityPort.ProvisioningPolicy LINK_AND_CREATE =
            new UserExternalIdentityPort.ProvisioningPolicy(true, true);

    @Test
    void existingLinkResolvesActiveUserAndRejectsDisabledUser() {
        WbUserMapper userMapper = mock(WbUserMapper.class);
        WbUserIdentityMapper identityMapper = mock(WbUserIdentityMapper.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        UserExternalIdentityAdapter adapter = new UserExternalIdentityAdapter(userMapper, identityMapper, encoder);

        WbUserIdentity link = new WbUserIdentity();
        link.setId(1L);
        link.setUserId(9L);
        link.setProvider("oidc");
        link.setExternalSubject("sub-9");
        link.setExternalUsername("old");
        when(identityMapper.selectOne(any())).thenReturn(link);

        WbUser activeUser = new WbUser();
        activeUser.setId(9L);
        activeUser.setUsername("alice");
        activeUser.setDisplayName("Alice");
        activeUser.setSystemRole("USER");
        activeUser.setStatus("ACTIVE");
        when(userMapper.selectById(9L)).thenReturn(activeUser);

        ExternalIdentity identity = new ExternalIdentity("oidc", "sub-9", "alice", "Alice Chen", "alice@example.com", true);
        UserExternalIdentityPort.ResolutionResult res = adapter.resolveOrProvision(identity, LINK_ONLY);
        assertThat(res.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.EXISTING_LINK);
        assertThat(res.account().username()).isEqualTo("alice");
        verify(identityMapper).updateById(any(WbUserIdentity.class));

        activeUser.setStatus("DISABLED");
        UserExternalIdentityPort.ResolutionResult disabledRes = adapter.resolveOrProvision(identity, LINK_ONLY);
        assertThat(disabledRes.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.ACCOUNT_DISABLED);
        assertThat(disabledRes.isSuccess()).isFalse();
    }

    @Test
    void autoLinkByUsernameRequiresExactValidUsernameAndBlocksSubjectHijackAndRaces() {
        WbUserMapper userMapper = mock(WbUserMapper.class);
        WbUserIdentityMapper identityMapper = mock(WbUserIdentityMapper.class);
        UserExternalIdentityAdapter adapter = new UserExternalIdentityAdapter(
                userMapper, identityMapper, mock(PasswordEncoder.class));

        // Malformed username containing stripped chars MUST NOT match local "admin"
        when(identityMapper.selectOne(any())).thenReturn(null);
        UserExternalIdentityPort.ResolutionResult rejectedStripped = adapter.resolveOrProvision(
                new ExternalIdentity("oidc", "sub-spoof", "管理员admin", "Spoof", "admin@corp.io", false),
                LINK_ONLY);
        assertThat(rejectedStripped.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.USER_NOT_PROVISIONED);
        verify(userMapper, never()).selectOne(any());

        // Unverified email MUST NOT auto-link; verified email MAY auto-link
        assertThat(UserExternalIdentityAdapter.resolveExactLinkUsername(
                new ExternalIdentity("oidc", "s1", null, "Bob", "bob@corp.io", false))).isNull();
        assertThat(UserExternalIdentityAdapter.resolveExactLinkUsername(
                new ExternalIdentity("oidc", "s1", null, "Bob", "bob@corp.io", true))).isEqualTo("bob@corp.io");

        WbUser alice = new WbUser();
        alice.setId(7L);
        alice.setUsername("alice");
        alice.setDisplayName("Alice");
        alice.setSystemRole("USER");
        alice.setStatus("ACTIVE");
        when(userMapper.selectOne(any())).thenReturn(alice);
        when(userMapper.selectForUpdate(7L)).thenReturn(alice);
        when(identityMapper.selectOne(any())).thenReturn(null, (WbUserIdentity) null);

        ExternalIdentity identity = new ExternalIdentity("oidc", "sub-new", "alice", "Alice", "alice@example.com", true);
        UserExternalIdentityPort.ResolutionResult linked = adapter.resolveOrProvision(identity, LINK_ONLY);
        assertThat(linked.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.LINKED_BY_USERNAME);
        verify(userMapper).selectForUpdate(7L);
        verify(identityMapper).insert(any(WbUserIdentity.class));

        // Already bound to another subject -> SUBJECT_CONFLICT
        WbUserIdentity existingDifferentSub = new WbUserIdentity();
        existingDifferentSub.setUserId(7L);
        existingDifferentSub.setProvider("oidc");
        existingDifferentSub.setExternalSubject("sub-original");
        when(identityMapper.selectOne(any())).thenReturn(null, existingDifferentSub);

        UserExternalIdentityPort.ResolutionResult conflict = adapter.resolveOrProvision(
                new ExternalIdentity("oidc", "sub-attacker", "alice", "Attacker", null, false),
                LINK_AND_CREATE);
        assertThat(conflict.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.SUBJECT_CONFLICT);
        assertThat(conflict.isSuccess()).isFalse();

        // Concurrent DuplicateKeyException for a different subject -> SUBJECT_CONFLICT instead of 500
        when(identityMapper.selectOne(any())).thenReturn(null, null, (WbUserIdentity) null);
        when(identityMapper.insert(any(WbUserIdentity.class))).thenThrow(new DuplicateKeyException("uk_provider_user"));
        UserExternalIdentityPort.ResolutionResult raceConflict = adapter.resolveOrProvision(
                new ExternalIdentity("oidc", "sub-racer", "alice", "Racer", null, false),
                LINK_ONLY);
        assertThat(raceConflict.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.SUBJECT_CONFLICT);
    }

    @Test
    void autoCreateUserProvisionsStandardUserWithoutForcedPasswordChangeAndRespectsDisabledFlag() {
        WbUserMapper userMapper = mock(WbUserMapper.class);
        WbUserIdentityMapper identityMapper = mock(WbUserIdentityMapper.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenReturn("$2a$10$randomhash");
        UserExternalIdentityAdapter adapter = new UserExternalIdentityAdapter(userMapper, identityMapper, encoder);

        when(identityMapper.selectOne(any())).thenReturn(null);
        when(userMapper.selectOne(any())).thenReturn(null);
        when(userMapper.selectCount(any())).thenReturn(0L);
        doAnswer(inv -> {
            WbUser u = inv.getArgument(0);
            u.setId(88L);
            return 1;
        }).when(userMapper).insert(any(WbUser.class));

        ExternalIdentity identity = new ExternalIdentity("oidc", "sub-88", "bob.li", "李博", "bob.li@corp.io", true);

        UserExternalIdentityPort.ResolutionResult blocked = adapter.resolveOrProvision(identity, LINK_ONLY);
        assertThat(blocked.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.USER_NOT_PROVISIONED);
        verify(userMapper, never()).insert(any(WbUser.class));

        UserExternalIdentityPort.ResolutionResult created = adapter.resolveOrProvision(identity, LINK_AND_CREATE);
        assertThat(created.outcome()).isEqualTo(UserExternalIdentityPort.ResolutionOutcome.PROVISIONED_NEW_USER);
        assertThat(created.account().id()).isEqualTo(88L);
        assertThat(created.account().mustChangePassword()).isFalse();

        ArgumentCaptor<WbUser> userCaptor = ArgumentCaptor.forClass(WbUser.class);
        verify(userMapper).insert(userCaptor.capture());
        assertThat(userCaptor.getValue().getUsername()).isEqualTo("bob.li");
        assertThat(userCaptor.getValue().getDisplayName()).isEqualTo("李博");
        assertThat(userCaptor.getValue().getSystemRole()).isEqualTo("USER");
        assertThat(userCaptor.getValue().getMustChangePassword()).isFalse();
        verify(identityMapper).insert(any(WbUserIdentity.class));
    }
}

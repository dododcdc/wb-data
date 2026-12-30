package com.wbdata.auth.sso;

import com.wbdata.auth.service.AuthUserAccountPort;

/**
 * auth.sso 域对外部身份绑定与用户开通的窄端口，由 user 域实现。
 */
public interface UserExternalIdentityPort {

    record ProvisioningPolicy(
            boolean autoLinkByUsername,
            boolean autoCreateUser
    ) {
    }

    enum ResolutionOutcome {
        EXISTING_LINK,
        LINKED_BY_USERNAME,
        PROVISIONED_NEW_USER,
        ACCOUNT_DISABLED,
        SUBJECT_CONFLICT,
        USER_NOT_PROVISIONED
    }

    record ResolutionResult(
            ResolutionOutcome outcome,
            AuthUserAccountPort.AuthUserAccount account,
            String detail
    ) {
        public boolean isSuccess() {
            return outcome == ResolutionOutcome.EXISTING_LINK
                    || outcome == ResolutionOutcome.LINKED_BY_USERNAME
                    || outcome == ResolutionOutcome.PROVISIONED_NEW_USER;
        }
    }

    ResolutionResult resolveOrProvision(ExternalIdentity identity, ProvisioningPolicy policy);
}

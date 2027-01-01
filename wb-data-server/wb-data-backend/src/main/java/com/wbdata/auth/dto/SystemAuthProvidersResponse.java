package com.wbdata.auth.dto;

import java.util.List;

public record SystemAuthProvidersResponse(
        boolean allowLocalLogin,
        boolean forceLocalLoginByEnv,
        boolean effectiveLocalLogin,
        List<ExternalAuthProviderResponse> envFallbackProviders,
        List<AuthProviderConfigResponse> providers
) {
}

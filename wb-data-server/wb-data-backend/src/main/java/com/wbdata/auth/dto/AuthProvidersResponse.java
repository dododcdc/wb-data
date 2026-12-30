package com.wbdata.auth.dto;

import java.util.List;

public record AuthProvidersResponse(
        boolean localLoginEnabled,
        List<ExternalAuthProviderResponse> providers
) {
}

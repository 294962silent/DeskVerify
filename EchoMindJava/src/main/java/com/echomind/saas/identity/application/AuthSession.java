package com.echomind.saas.identity.application;

import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.AuthUser;
import com.echomind.saas.identity.domain.TenantOption;
import com.echomind.saas.identity.security.JwtTokenService.IssuedAccessToken;

public record AuthSession(
        IssuedAccessToken accessToken,
        String refreshToken,
        AuthUser user,
        TenantOption tenant,
        ActorScope actor
) {
}

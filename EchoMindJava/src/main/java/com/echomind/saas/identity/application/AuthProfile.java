package com.echomind.saas.identity.application;

import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.AuthUser;
import com.echomind.saas.identity.domain.TenantOption;

public record AuthProfile(AuthUser user, TenantOption tenant, ActorScope actor) {
}

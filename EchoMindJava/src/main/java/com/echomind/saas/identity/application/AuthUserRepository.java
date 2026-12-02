package com.echomind.saas.identity.application;

import com.echomind.saas.identity.domain.AuthUser;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.TenantOption;
import com.echomind.saas.identity.domain.UserId;
import java.util.List;
import java.util.Optional;

public interface AuthUserRepository {

    Optional<AuthUser> findByEmail(String email);

    Optional<AuthUser> findById(UserId userId);

    List<TenantOption> findActiveTenants(UserId userId);

    Optional<TenantOption> findTenant(TenantId tenantId);
}

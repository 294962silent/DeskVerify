package com.echomind.saas.rag.cache;

import com.echomind.saas.identity.domain.TenantId;

public interface RagEpochProvider {

    long current(TenantId tenantId);

    void publishCommitted(TenantId tenantId, long epoch);
}

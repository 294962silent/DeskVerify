package com.echomind.saas.ratelimit;

public interface TenantRateLimiter {

    RateLimitDecision acquire(RateLimitEndpoint endpoint, String tenantId);
}

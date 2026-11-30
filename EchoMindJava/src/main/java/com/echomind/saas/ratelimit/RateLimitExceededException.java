package com.echomind.saas.ratelimit;

import java.util.Objects;

public final class RateLimitExceededException extends RuntimeException {

    private final RateLimitEndpoint endpoint;
    private final String tenantId;
    private final RateLimitDecision decision;

    public RateLimitExceededException(
            RateLimitEndpoint endpoint, String tenantId, RateLimitDecision decision) {
        super("rate limit exceeded for endpoint " + endpoint.key());
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.tenantId = tenantId;
        this.decision = Objects.requireNonNull(decision, "decision");
    }

    public RateLimitEndpoint endpoint() {
        return endpoint;
    }

    public String tenantId() {
        return tenantId;
    }

    public RateLimitDecision decision() {
        return decision;
    }
}

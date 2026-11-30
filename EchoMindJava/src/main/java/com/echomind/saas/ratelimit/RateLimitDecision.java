package com.echomind.saas.ratelimit;

public record RateLimitDecision(
        boolean allowed,
        long limit,
        long remaining,
        long retryAfterMillis,
        boolean degraded
) {
    public RateLimitDecision {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must not be negative");
        }
        if (remaining < 0) {
            throw new IllegalArgumentException("remaining must not be negative");
        }
        if (retryAfterMillis < 0) {
            throw new IllegalArgumentException("retryAfterMillis must not be negative");
        }
    }

    public static RateLimitDecision allowed(long limit, long remaining, boolean degraded) {
        return new RateLimitDecision(true, limit, remaining, 0, degraded);
    }

    public static RateLimitDecision rejected(long limit, long retryAfterMillis, boolean degraded) {
        return new RateLimitDecision(false, limit, 0, Math.max(1, retryAfterMillis), degraded);
    }

    public long retryAfterSeconds() {
        return retryAfterMillis <= 0 ? 0 : Math.max(1, (retryAfterMillis + 999) / 1000);
    }
}

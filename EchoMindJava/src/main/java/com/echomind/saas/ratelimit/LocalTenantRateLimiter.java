package com.echomind.saas.ratelimit;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class LocalTenantRateLimiter {

    private final RateLimitProperties properties;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    public LocalTenantRateLimiter(RateLimitProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    public RateLimitDecision acquire(
            RateLimitEndpoint endpoint, String tenantId, RateLimitProperties.Quota quota) {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(quota, "quota");

        long limit = Math.max(1, quota.getLimit() / Math.max(1, properties.getFallbackInstanceCount()));
        long windowNanos = quota.getWindow().toNanos();
        String key = endpoint.key() + ":" + tenantId;

        if (windows.size() > properties.getFallbackMaxTenants()) {
            windows.keySet().stream().findFirst().ifPresent(windows::remove);
        }
        Window window = windows.computeIfAbsent(key, ignored -> new Window());
        synchronized (window) {
            long now = System.nanoTime();
            while (!window.timestamps.isEmpty()
                    && now - window.timestamps.peekFirst() >= windowNanos) {
                window.timestamps.removeFirst();
            }
            if (window.timestamps.size() >= limit) {
                long oldest = window.timestamps.peekFirst();
                long retryNanos = Math.max(1, oldest + windowNanos - now);
                return RateLimitDecision.rejected(
                        limit, Math.max(1, TimeUnit.NANOSECONDS.toMillis(retryNanos)), true);
            }
            window.timestamps.addLast(now);
            return RateLimitDecision.allowed(
                    limit, Math.max(0, limit - window.timestamps.size()), true);
        }
    }

    private static final class Window {
        private final ArrayDeque<Long> timestamps = new ArrayDeque<>();
    }
}

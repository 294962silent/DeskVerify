package com.echomind.saas.ratelimit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RedisTenantRateLimiter implements TenantRateLimiter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RedisTenantRateLimiter.class);

    private final RateLimitProperties properties;
    private final RateLimitRedisStore store;
    private final LocalTenantRateLimiter fallback;
    private final RedisCircuitBreaker breaker;
    private final MeterRegistry meterRegistry;

    public RedisTenantRateLimiter(
            RateLimitProperties properties,
            RateLimitRedisStore store,
            LocalTenantRateLimiter fallback,
            MeterRegistry meterRegistry) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.store = Objects.requireNonNull(store, "store");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry");
        this.breaker = new RedisCircuitBreaker(
                properties.getBreaker().getFailureThreshold(),
                properties.getBreaker().getOpenDuration());
    }

    @Override
    public RateLimitDecision acquire(RateLimitEndpoint endpoint, String tenantId) {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(tenantId, "tenantId");
        RateLimitProperties.Quota quota = properties.quotaFor(endpoint, tenantId);

        if (!properties.isEnabled()) {
            return RateLimitDecision.allowed(quota.getLimit(), quota.getLimit(), false);
        }
        if (!breaker.allowRequest()) {
            incrementCounter("redis_ratelimit_degraded_total", endpoint,
                    "reason", "circuit_open");
            return fallback.acquire(endpoint, tenantId, quota);
        }

        long started = System.nanoTime();
        try {
            RateLimitRedisStore.RateLimitReply reply = store.evaluate(
                    "dv:rl:" + endpoint.key() + ":" + tenantId,
                    quota.getWindow().toMillis(),
                    quota.getLimit(),
                    UUID.randomUUID().toString());
            breaker.recordSuccess();
            if (reply.allowed()) {
                incrementCounter("redis_ratelimit_allowed_total", endpoint);
                return RateLimitDecision.allowed(
                        quota.getLimit(),
                        Math.max(0, quota.getLimit() - reply.count()),
                        false);
            }
            incrementCounter("redis_ratelimit_rejected_total", endpoint);
            return RateLimitDecision.rejected(
                    quota.getLimit(), reply.retryAfterMillis(), false);
        } catch (RateLimitStoreException exception) {
            boolean opened = breaker.recordFailure();
            incrementCounter("redis_ratelimit_degraded_total", endpoint,
                    "reason", opened ? "breaker_opened" : "redis_error");
            if (opened) {
                LOGGER.warn("rate_limit_redis_degraded endpoint={} reason=breaker_opened cause={}",
                        endpoint.key(), rootCause(exception));
            } else {
                LOGGER.debug("rate_limit_redis_degraded endpoint={} reason=redis_error",
                        endpoint.key());
            }
            return fallback.acquire(endpoint, tenantId, quota);
        } finally {
            recordLatency(endpoint, System.nanoTime() - started);
        }
    }

    private void incrementCounter(
            String name, RateLimitEndpoint endpoint, String... extraTags) {
        String[] tags = new String[extraTags.length + 2];
        tags[0] = "endpoint";
        tags[1] = endpoint.key();
        System.arraycopy(extraTags, 0, tags, 2, extraTags.length);
        Counter counter = meterRegistry.counter(name, tags);
        if (counter != null) {
            counter.increment();
        }
    }

    private void recordLatency(RateLimitEndpoint endpoint, long nanos) {
        Timer timer = meterRegistry.timer("redis_ratelimit_latency", "endpoint", endpoint.key());
        if (timer != null) {
            timer.record(nanos, TimeUnit.NANOSECONDS);
        }
    }

    private static String rootCause(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }
}

package com.echomind.saas.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RedisTenantRateLimiterTest {

    private RateLimitProperties properties;
    private FakeStore store;
    private RedisTenantRateLimiter limiter;

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        properties.getChat().setLimit(2);
        properties.getChat().setWindow(Duration.ofMinutes(1));
        properties.getSearch().setLimit(3);
        properties.getBreaker().setFailureThreshold(2);
        properties.getBreaker().setOpenDuration(Duration.ofMillis(50));
        properties.validate();
        store = new FakeStore();
        limiter = new RedisTenantRateLimiter(
                properties,
                store,
                new LocalTenantRateLimiter(properties),
                new SimpleMeterRegistry());
    }

    @Test
    void allowsWhenStoreAllowsAndUsesUniqueMembers() {
        store.reply = new RateLimitRedisStore.RateLimitReply(true, 1, 0);

        RateLimitDecision first = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");
        RateLimitDecision second = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");

        assertThat(first.allowed()).isTrue();
        assertThat(first.limit()).isEqualTo(2);
        assertThat(first.remaining()).isEqualTo(1);
        assertThat(first.degraded()).isFalse();
        assertThat(second.allowed()).isTrue();
        assertThat(store.members).hasSize(2).doesNotHaveDuplicates();
        assertThat(store.lastLimit).isEqualTo(2);
        assertThat(store.lastWindowMillis).isEqualTo(60_000);
    }

    @Test
    void returnsRetryAfterFromStore() {
        store.reply = new RateLimitRedisStore.RateLimitReply(false, 2, 1500);

        RateLimitDecision decision = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.remaining()).isZero();
        assertThat(decision.retryAfterMillis()).isEqualTo(1500);
        assertThat(decision.retryAfterSeconds()).isEqualTo(2);
    }

    @Test
    void fallsBackAndOpensBreakerAfterFailures() {
        store.failure = new RateLimitStoreException("boom", new IllegalStateException("redis down"));

        RateLimitDecision first = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");
        RateLimitDecision second = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");
        RateLimitDecision third = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");

        assertThat(first.degraded()).isTrue();
        assertThat(second.degraded()).isTrue();
        assertThat(third.degraded()).isTrue();
        assertThat(store.calls.get()).isEqualTo(2);
    }

    @Test
    void halfOpenProbeRecovers() throws InterruptedException {
        store.failure = new RateLimitStoreException("boom", new IllegalStateException("redis down"));
        limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");
        limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");

        store.failure = null;
        store.reply = new RateLimitRedisStore.RateLimitReply(true, 1, 0);
        Thread.sleep(80);

        RateLimitDecision recovered = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");

        assertThat(recovered.allowed()).isTrue();
        assertThat(recovered.degraded()).isFalse();
        assertThat(store.calls.get()).isEqualTo(3);
    }

    @Test
    void disabledSkipsStore() {
        properties.setEnabled(false);
        store.reply = new RateLimitRedisStore.RateLimitReply(false, 2, 1000);

        RateLimitDecision decision = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a");

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.limit()).isEqualTo(2);
        assertThat(store.calls.get()).isZero();
    }

    @Test
    void tenantOverrideChangesLimit() {
        properties.getTenantChat().put(
                "acme", new RateLimitProperties.Quota(7, Duration.ofMinutes(1)));
        store.reply = new RateLimitRedisStore.RateLimitReply(true, 1, 0);

        limiter.acquire(RateLimitEndpoint.CHAT, "acme");

        assertThat(store.lastLimit).isEqualTo(7);
    }

    private static final class FakeStore implements RateLimitRedisStore {

        private final AtomicInteger calls = new AtomicInteger();
        private final List<String> members = new ArrayList<>();
        private volatile RateLimitReply reply = new RateLimitReply(true, 1, 0);
        private volatile RuntimeException failure;
        private volatile long lastLimit;
        private volatile long lastWindowMillis;

        @Override
        public RateLimitReply evaluate(String key, long windowMillis, long limit, String member) {
            calls.incrementAndGet();
            lastLimit = limit;
            lastWindowMillis = windowMillis;
            members.add(member);
            if (failure != null) {
                throw failure;
            }
            return reply;
        }
    }
}

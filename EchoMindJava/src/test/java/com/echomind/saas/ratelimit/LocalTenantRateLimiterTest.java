package com.echomind.saas.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LocalTenantRateLimiterTest {

    private RateLimitProperties properties;
    private LocalTenantRateLimiter limiter;

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        properties.setFallbackInstanceCount(3);
        properties.getChat().setLimit(60);
        properties.getChat().setWindow(Duration.ofMinutes(1));
        limiter = new LocalTenantRateLimiter(properties);
    }

    @Test
    void dividesQuotaByInstanceCount() {
        for (int i = 0; i < 20; i++) {
            assertThat(limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a", quota()).allowed())
                    .isTrue();
        }

        RateLimitDecision rejected = limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a", quota());

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.limit()).isEqualTo(20);
        assertThat(rejected.retryAfterMillis()).isPositive();
        assertThat(rejected.degraded()).isTrue();
    }

    @Test
    void isolatesTenants() {
        for (int i = 0; i < 20; i++) {
            limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a", quota());
        }

        assertThat(limiter.acquire(RateLimitEndpoint.CHAT, "tenant-a", quota()).allowed()).isFalse();
        assertThat(limiter.acquire(RateLimitEndpoint.CHAT, "tenant-b", quota()).allowed()).isTrue();
    }

    @Test
    void releasesExpiredWindow() throws InterruptedException {
        properties.getChat().setLimit(1);
        properties.getChat().setWindow(Duration.ofMillis(50));
        LocalTenantRateLimiter shortWindow = new LocalTenantRateLimiter(properties);

        assertThat(shortWindow.acquire(RateLimitEndpoint.CHAT, "tenant-a", quota()).allowed())
                .isTrue();
        assertThat(shortWindow.acquire(RateLimitEndpoint.CHAT, "tenant-a", quota()).allowed())
                .isFalse();

        Thread.sleep(150);

        assertThat(shortWindow.acquire(RateLimitEndpoint.CHAT, "tenant-a", quota()).allowed())
                .isTrue();
    }

    private RateLimitProperties.Quota quota() {
        return properties.getChat();
    }
}

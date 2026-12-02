package com.echomind.saas.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RateLimitPropertiesTest {

    @Test
    void defaultsUseEndpointQuotas() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.validate();

        assertThat(properties.quotaFor(RateLimitEndpoint.CHAT, "tenant-a").getLimit()).isEqualTo(60);
        assertThat(properties.quotaFor(RateLimitEndpoint.SEARCH, "tenant-a").getLimit()).isEqualTo(120);
        assertThat(properties.quotaFor(RateLimitEndpoint.CHAT_USER, "tenant-a:user-a").getLimit())
                .isEqualTo(10);
        assertThat(properties.quotaFor(RateLimitEndpoint.CHAT_DAILY, "tenant-a:user-a").getLimit())
                .isEqualTo(100);
        assertThat(properties.quotaFor(RateLimitEndpoint.CHAT_DAILY, "tenant-a:user-a").getWindow())
                .isEqualTo(Duration.ofDays(1));
        assertThat(properties.quotaFor(RateLimitEndpoint.AUTH_LOGIN, "a@b.test|127.0.0.1").getLimit())
                .isEqualTo(10);
        assertThat(properties.quotaFor(RateLimitEndpoint.AUTH_LOGIN, "a@b.test|127.0.0.1").getWindow())
                .isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.quotaFor(RateLimitEndpoint.CHAT, "tenant-a").getWindow())
                .isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void tenantOverrideWins() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.getTenantChat().put(
                "acme", new RateLimitProperties.Quota(7, Duration.ofSeconds(30)));
        properties.validate();

        assertThat(properties.quotaFor(RateLimitEndpoint.CHAT, "acme").getLimit()).isEqualTo(7);
        assertThat(properties.quotaFor(RateLimitEndpoint.CHAT, "other").getLimit()).isEqualTo(60);
    }

    @Test
    void rejectsZeroLimit() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.getChat().setLimit(0);

        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chat.limit");
    }

    @Test
    void rejectsNonPositiveWindow() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.getSearch().setWindow(Duration.ZERO);

        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("search.window");
    }

    @Test
    void rejectsInvalidFallbackAndBreakerValues() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setFallbackInstanceCount(0);
        assertThatThrownBy(properties::validate)
                .hasMessageContaining("fallback-instance-count");

        RateLimitProperties breakerProperties = new RateLimitProperties();
        breakerProperties.getBreaker().setFailureThreshold(0);
        assertThatThrownBy(breakerProperties::validate)
                .hasMessageContaining("failure-threshold");
    }
}

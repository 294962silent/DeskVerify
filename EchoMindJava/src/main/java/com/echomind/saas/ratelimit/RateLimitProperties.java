package com.echomind.saas.ratelimit;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "echomind.rate-limit")
public class RateLimitProperties {

    private boolean enabled = true;
    private Duration redisTimeout = Duration.ofMillis(250);
    private int fallbackInstanceCount = 1;
    private int fallbackMaxTenants = 10_000;
    private Quota chat = new Quota(60, Duration.ofMinutes(1));
    private Quota search = new Quota(120, Duration.ofMinutes(1));
    private Quota chatUser = new Quota(10, Duration.ofMinutes(1));
    private Quota chatDaily = new Quota(100, Duration.ofDays(1));
    private Quota authLogin = new Quota(10, Duration.ofMinutes(1));
    private Map<String, Quota> tenantChat = new HashMap<>();
    private Map<String, Quota> tenantSearch = new HashMap<>();
    private Breaker breaker = new Breaker();

    @PostConstruct
    void validate() {
        requireQuota(chat, "chat");
        requireQuota(search, "search");
        requireQuota(chatUser, "chat-user");
        requireQuota(chatDaily, "chat-daily");
        requireQuota(authLogin, "auth-login");
        if (tenantChat != null) {
            tenantChat.forEach((tenantId, quota) -> requireQuota(quota, "tenant-chat." + tenantId));
        }
        if (tenantSearch != null) {
            tenantSearch.forEach((tenantId, quota) -> requireQuota(quota, "tenant-search." + tenantId));
        }
        if (fallbackInstanceCount < 1) {
            throw new IllegalStateException(
                    "echomind.rate-limit.fallback-instance-count must be >= 1");
        }
        if (fallbackMaxTenants < 1) {
            throw new IllegalStateException(
                    "echomind.rate-limit.fallback-max-tenants must be >= 1");
        }
        if (redisTimeout == null || redisTimeout.isZero() || redisTimeout.isNegative()) {
            throw new IllegalStateException(
                    "echomind.rate-limit.redis-timeout must be positive");
        }
        if (breaker == null) {
            throw new IllegalStateException("echomind.rate-limit.breaker must be configured");
        }
        if (breaker.getFailureThreshold() < 1) {
            throw new IllegalStateException(
                    "echomind.rate-limit.breaker.failure-threshold must be >= 1");
        }
        if (breaker.getOpenDuration() == null
                || breaker.getOpenDuration().isZero()
                || breaker.getOpenDuration().isNegative()) {
            throw new IllegalStateException(
                    "echomind.rate-limit.breaker.open-duration must be positive");
        }
    }

    public Quota quotaFor(RateLimitEndpoint endpoint, String tenantId) {
        Quota override = switch (endpoint) {
            case CHAT -> tenantChat == null ? null : tenantChat.get(tenantId);
            case SEARCH -> tenantSearch == null ? null : tenantSearch.get(tenantId);
            case CHAT_USER, CHAT_DAILY, AUTH_LOGIN -> null;
        };
        if (override != null) {
            return override;
        }
        return switch (endpoint) {
            case CHAT -> chat;
            case SEARCH -> search;
            case CHAT_USER -> chatUser;
            case CHAT_DAILY -> chatDaily;
            case AUTH_LOGIN -> authLogin;
        };
    }

    private static void requireQuota(Quota quota, String name) {
        if (quota == null) {
            throw new IllegalStateException("echomind.rate-limit." + name + " must be configured");
        }
        if (quota.getLimit() <= 0) {
            throw new IllegalStateException("echomind.rate-limit." + name + ".limit must be > 0");
        }
        if (quota.getWindow() == null
                || quota.getWindow().isZero()
                || quota.getWindow().isNegative()) {
            throw new IllegalStateException(
                    "echomind.rate-limit." + name + ".window must be positive");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getRedisTimeout() {
        return redisTimeout;
    }

    public void setRedisTimeout(Duration redisTimeout) {
        this.redisTimeout = redisTimeout;
    }

    public int getFallbackInstanceCount() {
        return fallbackInstanceCount;
    }

    public void setFallbackInstanceCount(int fallbackInstanceCount) {
        this.fallbackInstanceCount = fallbackInstanceCount;
    }

    public int getFallbackMaxTenants() {
        return fallbackMaxTenants;
    }

    public void setFallbackMaxTenants(int fallbackMaxTenants) {
        this.fallbackMaxTenants = fallbackMaxTenants;
    }

    public Quota getChat() {
        return chat;
    }

    public void setChat(Quota chat) {
        this.chat = chat;
    }

    public Quota getSearch() {
        return search;
    }

    public void setSearch(Quota search) {
        this.search = search;
    }

    public Quota getChatUser() {
        return chatUser;
    }

    public void setChatUser(Quota chatUser) {
        this.chatUser = chatUser;
    }

    public Quota getChatDaily() {
        return chatDaily;
    }

    public void setChatDaily(Quota chatDaily) {
        this.chatDaily = chatDaily;
    }

    public Quota getAuthLogin() {
        return authLogin;
    }

    public void setAuthLogin(Quota authLogin) {
        this.authLogin = authLogin;
    }

    public Map<String, Quota> getTenantChat() {
        return tenantChat;
    }

    public void setTenantChat(Map<String, Quota> tenantChat) {
        this.tenantChat = tenantChat;
    }

    public Map<String, Quota> getTenantSearch() {
        return tenantSearch;
    }

    public void setTenantSearch(Map<String, Quota> tenantSearch) {
        this.tenantSearch = tenantSearch;
    }

    public Breaker getBreaker() {
        return breaker;
    }

    public void setBreaker(Breaker breaker) {
        this.breaker = breaker;
    }

    public static class Quota {
        private long limit;
        private Duration window = Duration.ofMinutes(1);

        public Quota() {
        }

        public Quota(long limit, Duration window) {
            this.limit = limit;
            this.window = window;
        }

        public long getLimit() {
            return limit;
        }

        public void setLimit(long limit) {
            this.limit = limit;
        }

        public Duration getWindow() {
            return window;
        }

        public void setWindow(Duration window) {
            this.window = window;
        }
    }

    public static class Breaker {
        private int failureThreshold = 3;
        private Duration openDuration = Duration.ofSeconds(5);

        public int getFailureThreshold() {
            return failureThreshold;
        }

        public void setFailureThreshold(int failureThreshold) {
            this.failureThreshold = failureThreshold;
        }

        public Duration getOpenDuration() {
            return openDuration;
        }

        public void setOpenDuration(Duration openDuration) {
            this.openDuration = openDuration;
        }
    }
}

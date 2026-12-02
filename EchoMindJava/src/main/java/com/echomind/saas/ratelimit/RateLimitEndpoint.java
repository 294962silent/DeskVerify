package com.echomind.saas.ratelimit;

public enum RateLimitEndpoint {
    CHAT("chat"),
    SEARCH("search"),
    CHAT_USER("chat-user"),
    CHAT_DAILY("chat-daily"),
    AUTH_LOGIN("auth-login");

    private final String key;

    RateLimitEndpoint(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }
}

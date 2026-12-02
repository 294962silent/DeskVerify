package com.echomind.saas.ratelimit;

public enum RateLimitEndpoint {
    CHAT("chat"),
    SEARCH("search"),
    CHAT_USER("chat-user"),
    CHAT_DAILY("chat-daily");

    private final String key;

    RateLimitEndpoint(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }
}

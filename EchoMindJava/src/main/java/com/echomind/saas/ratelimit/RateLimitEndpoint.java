package com.echomind.saas.ratelimit;

public enum RateLimitEndpoint {
    CHAT("chat"),
    SEARCH("search");

    private final String key;

    RateLimitEndpoint(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }
}

package com.echomind.saas.ratelimit;

public interface RateLimitRedisStore {

    RateLimitReply evaluate(String key, long windowMillis, long limit, String member);

    record RateLimitReply(boolean allowed, long count, long retryAfterMillis) {
    }
}

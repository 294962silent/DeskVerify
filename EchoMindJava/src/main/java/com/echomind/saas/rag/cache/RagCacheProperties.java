package com.echomind.saas.rag.cache;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "echomind.rag-cache")
public class RagCacheProperties {

    private boolean enabled = true;
    private Duration ttl = Duration.ofMinutes(5);
    private Duration jitter = Duration.ofSeconds(60);
    private Duration negativeTtl = Duration.ofSeconds(30);
    private Duration negativeJitter = Duration.ofSeconds(5);
    private Duration epochTtl = Duration.ofSeconds(5);
    private Duration lockTtl = Duration.ofSeconds(10);
    private Duration lockWait = Duration.ofSeconds(2);
    private int breakerFailureThreshold = 3;
    private Duration breakerOpenDuration = Duration.ofSeconds(5);

    @PostConstruct
    void validate() {
        requirePositive(ttl, "ttl");
        requireNonNegative(jitter, "jitter");
        requirePositive(negativeTtl, "negative-ttl");
        requireNonNegative(negativeJitter, "negative-jitter");
        requirePositive(epochTtl, "epoch-ttl");
        requirePositive(lockTtl, "lock-ttl");
        requireNonNegative(lockWait, "lock-wait");
        if (breakerFailureThreshold < 1) {
            throw new IllegalStateException(
                    "echomind.rag-cache.breaker-failure-threshold must be >= 1");
        }
        requirePositive(breakerOpenDuration, "breaker-open-duration");
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalStateException("echomind.rag-cache." + name + " must be positive");
        }
    }

    private static void requireNonNegative(Duration value, String name) {
        if (value == null || value.isNegative()) {
            throw new IllegalStateException(
                    "echomind.rag-cache." + name + " must not be negative");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    public Duration getJitter() {
        return jitter;
    }

    public void setJitter(Duration jitter) {
        this.jitter = jitter;
    }

    public Duration getNegativeTtl() {
        return negativeTtl;
    }

    public void setNegativeTtl(Duration negativeTtl) {
        this.negativeTtl = negativeTtl;
    }

    public Duration getNegativeJitter() {
        return negativeJitter;
    }

    public void setNegativeJitter(Duration negativeJitter) {
        this.negativeJitter = negativeJitter;
    }

    public Duration getEpochTtl() {
        return epochTtl;
    }

    public void setEpochTtl(Duration epochTtl) {
        this.epochTtl = epochTtl;
    }

    public Duration getLockTtl() {
        return lockTtl;
    }

    public void setLockTtl(Duration lockTtl) {
        this.lockTtl = lockTtl;
    }

    public Duration getLockWait() {
        return lockWait;
    }

    public void setLockWait(Duration lockWait) {
        this.lockWait = lockWait;
    }

    public int getBreakerFailureThreshold() {
        return breakerFailureThreshold;
    }

    public void setBreakerFailureThreshold(int breakerFailureThreshold) {
        this.breakerFailureThreshold = breakerFailureThreshold;
    }

    public Duration getBreakerOpenDuration() {
        return breakerOpenDuration;
    }

    public void setBreakerOpenDuration(Duration breakerOpenDuration) {
        this.breakerOpenDuration = breakerOpenDuration;
    }
}

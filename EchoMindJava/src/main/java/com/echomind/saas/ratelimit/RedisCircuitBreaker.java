package com.echomind.saas.ratelimit;

import java.time.Duration;
import java.util.Objects;

final class RedisCircuitBreaker {

    private enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int failureThreshold;
    private final long openNanos;
    private State state = State.CLOSED;
    private int consecutiveFailures;
    private long openUntil;
    private boolean probeInFlight;

    RedisCircuitBreaker(int failureThreshold, Duration openDuration) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be >= 1");
        }
        Objects.requireNonNull(openDuration, "openDuration");
        if (openDuration.isZero() || openDuration.isNegative()) {
            throw new IllegalArgumentException("openDuration must be positive");
        }
        this.failureThreshold = failureThreshold;
        this.openNanos = openDuration.toNanos();
    }

    synchronized boolean allowRequest() {
        if (state == State.OPEN) {
            if (System.nanoTime() < openUntil) {
                return false;
            }
            state = State.HALF_OPEN;
            probeInFlight = false;
        }
        if (state == State.HALF_OPEN) {
            if (probeInFlight) {
                return false;
            }
            probeInFlight = true;
            return true;
        }
        return true;
    }

    synchronized void recordSuccess() {
        consecutiveFailures = 0;
        probeInFlight = false;
        state = State.CLOSED;
        openUntil = 0;
    }

    synchronized boolean recordFailure() {
        consecutiveFailures++;
        probeInFlight = false;
        if (state == State.HALF_OPEN || consecutiveFailures >= failureThreshold) {
            boolean openedNow = state != State.OPEN;
            state = State.OPEN;
            openUntil = System.nanoTime() + openNanos;
            return openedNow;
        }
        return false;
    }
}

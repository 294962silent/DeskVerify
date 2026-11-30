package com.echomind.redis;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public final class CacheMetrics {

    private final MeterRegistry registry;

    public CacheMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    public void increment(String name, String... tags) {
        Counter counter = registry.counter(name, tags);
        if (counter != null) {
            counter.increment();
        }
    }

    public void record(String name, long nanos, String... tags) {
        Timer timer = registry.timer(name, tags);
        if (timer != null) {
            timer.record(nanos, TimeUnit.NANOSECONDS);
        }
    }
}

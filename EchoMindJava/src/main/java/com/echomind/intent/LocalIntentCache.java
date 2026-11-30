package com.echomind.intent;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public final class LocalIntentCache implements IntentCache {

    private final IntentCacheProperties properties;
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    public LocalIntentCache(IntentCacheProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Override
    public IntentResult get(
            String tenantId, String message, List<Map<String, String>> history) {
        String key = key(tenantId, message, history);
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (System.nanoTime() >= entry.expiresAtNanos()) {
            entries.remove(key, entry);
            return null;
        }
        return entry.result();
    }

    @Override
    public void put(
            String tenantId,
            String message,
            List<Map<String, String>> history,
            IntentResult result) {
        if (entries.size() >= properties.getMaxLocalEntries()) {
            entries.keySet().stream().findFirst().ifPresent(entries::remove);
        }
        long ttlNanos = ttlNanos();
        entries.put(
                key(tenantId, message, history),
                new Entry(result, System.nanoTime() + ttlNanos));
    }

    private long ttlNanos() {
        long baseMillis = Math.max(1, properties.getTtl().toMillis());
        long jitterMillis = properties.getJitter().toMillis();
        long ttlMillis = jitterMillis <= 0
                ? baseMillis
                : baseMillis + ThreadLocalRandom.current().nextLong(jitterMillis + 1);
        return ttlMillis * 1_000_000L;
    }

    private String key(
            String tenantId, String message, List<Map<String, String>> history) {
        return IntentCacheKey.key(
                tenantId, properties.getRecognizerVersion(), message, history);
    }

    private record Entry(IntentResult result, long expiresAtNanos) {
    }
}

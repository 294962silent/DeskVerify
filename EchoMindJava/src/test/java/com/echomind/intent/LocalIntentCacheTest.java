package com.echomind.intent;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LocalIntentCacheTest {

    @Test
    void cachesPerTenantAndExpires() throws InterruptedException {
        IntentCacheProperties properties = new IntentCacheProperties();
        properties.setTtl(Duration.ofMillis(60));
        properties.setJitter(Duration.ZERO);
        properties.validate();
        LocalIntentCache cache = new LocalIntentCache(properties);
        IntentResult result = new IntentResult(
                IntentCategory.REFUND,
                0.9,
                UrgencyLevel.LOW,
                "billing",
                Map.of(),
                "reason",
                10,
                Map.of());

        cache.put("tenant-a", "退款", List.of(), result);

        assertThat(cache.get("tenant-a", "退款", List.of())).isEqualTo(result);
        assertThat(cache.get("tenant-b", "退款", List.of())).isNull();

        Thread.sleep(100);

        assertThat(cache.get("tenant-a", "退款", List.of())).isNull();
    }
}

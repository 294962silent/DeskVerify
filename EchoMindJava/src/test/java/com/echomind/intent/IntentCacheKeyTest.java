package com.echomind.intent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IntentCacheKeyTest {

    @Test
    void lengthPrefixedMaterialSeparatesMessageAndHistoryBoundaries() {
        String left = IntentCacheKey.material("ab", List.of(history("c")));
        String right = IntentCacheKey.material("a", List.of(history("bc")));

        assertThat(left).isNotEqualTo(right);
    }

    @Test
    void keyIsCaseAndWhitespaceInsensitiveButTenantAndVersionScoped() {
        String key = IntentCacheKey.key("tenant-a", "v1", "  REFUND  ", List.of());

        assertThat(key).isEqualTo(
                IntentCacheKey.key("tenant-a", "v1", "refund", List.of()));
        assertThat(key).isNotEqualTo(
                IntentCacheKey.key("tenant-b", "v1", "refund", List.of()));
        assertThat(key).isNotEqualTo(
                IntentCacheKey.key("tenant-a", "v2", "refund", List.of()));
    }

    @Test
    void historyOrderAffectsTheKey() {
        String first = IntentCacheKey.key(
                "tenant-a", "v1", "refund",
                List.of(history("hello"), history("thanks")));
        String reordered = IntentCacheKey.key(
                "tenant-a", "v1", "refund",
                List.of(history("thanks"), history("hello")));

        assertThat(first).isNotEqualTo(reordered);
    }

    private static Map<String, String> history(String content) {
        return Map.of("role", "user", "content", content);
    }
}

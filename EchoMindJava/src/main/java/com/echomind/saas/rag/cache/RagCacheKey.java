package com.echomind.saas.rag.cache;

import com.echomind.saas.rag.application.KnowledgeSearchScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;
import java.util.stream.Collectors;

public final class RagCacheKey {

    private RagCacheKey() {
    }

    public static String build(
            KnowledgeSearchScope scope, long epoch, String model, int topK, String query) {
        return "dv:rag:"
                + scope.tenantId().value()
                + ":" + aclFingerprint(scope)
                + ":" + epoch
                + ":" + model
                + ":" + topK
                + ":" + sha256(normalizeQuery(query));
    }

    public static String lockKey(String cacheKey) {
        return "dv:lock:" + cacheKey;
    }

    public static String aclFingerprint(KnowledgeSearchScope scope) {
        if (scope.tenantWide()) {
            return "tenant";
        }
        String material = scope.customerIds().stream()
                .sorted()
                .map(value -> value.length() + ":" + value)
                .collect(Collectors.joining(","));
        return "customers-" + sha256(material).substring(0, 16);
    }

    public static String normalizeQuery(String query) {
        String normalized = Normalizer.normalize(query, Normalizer.Form.NFKC)
                .strip()
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ");
        return normalized;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }
}

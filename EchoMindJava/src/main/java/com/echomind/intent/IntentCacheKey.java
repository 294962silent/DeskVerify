package com.echomind.intent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class IntentCacheKey {

    private IntentCacheKey() {
    }

    static String key(
            String tenantId,
            String recognizerVersion,
            String message,
            List<Map<String, String>> history) {
        return "dv:intent:"
                + safe(tenantId, "default")
                + ":" + safe(recognizerVersion, "v1")
                + ":" + sha256(material(message, history));
    }

    static String material(String message, List<Map<String, String>> history) {
        StringBuilder material = new StringBuilder();
        append(material, normalize(message));
        if (history != null && !history.isEmpty()) {
            int start = Math.max(0, history.size() - 3);
            for (Map<String, String> item : history.subList(start, history.size())) {
                append(material, normalize(item.getOrDefault("role", "")));
                append(material, normalize(item.getOrDefault("content", "")));
            }
        }
        return material.toString();
    }

    private static void append(StringBuilder material, String value) {
        material.append(value.length()).append(':').append(value);
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKC)
                .strip()
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ");
    }

    private static String safe(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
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

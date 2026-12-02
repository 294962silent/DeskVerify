package com.echomind.saas.conversation.application;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;

public final class ConversationCursor {

    private ConversationCursor() {
    }

    public static String encode(Instant at, String id) {
        String raw = at + "|" + id;
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decode(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            String raw = new String(
                    Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
            int separator = raw.indexOf('|');
            if (separator <= 0 || separator == raw.length() - 1) {
                throw new IllegalArgumentException("invalid cursor");
            }
            return new Cursor(
                    Instant.parse(raw.substring(0, separator)),
                    raw.substring(separator + 1));
        } catch (IllegalArgumentException | DateTimeParseException exception) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }

    public record Cursor(Instant at, String id) {
    }
}

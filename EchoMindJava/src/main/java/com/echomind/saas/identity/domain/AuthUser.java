package com.echomind.saas.identity.domain;

import java.util.Objects;

public record AuthUser(
        String id,
        String email,
        String displayName,
        String passwordHash,
        String status
) {
    public AuthUser {
        id = requireText(id, "id");
        email = Objects.requireNonNull(email, "email");
        displayName = requireText(displayName, "displayName");
        passwordHash = Objects.requireNonNull(passwordHash, "passwordHash");
        status = requireText(status, "status");
    }

    public boolean active() {
        return "ACTIVE".equals(status);
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }
}

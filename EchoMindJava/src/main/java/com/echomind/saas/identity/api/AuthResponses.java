package com.echomind.saas.identity.api;

import java.util.List;

public final class AuthResponses {

    private AuthResponses() {
    }

    public record Session(
            String accessToken,
            String refreshToken,
            String tokenType,
            long expiresIn,
            User user,
            Tenant tenant,
            List<String> roles,
            List<String> customerIds
    ) {
    }

    public record Me(
            User user,
            Tenant tenant,
            List<String> roles,
            List<String> customerIds
    ) {
    }

    public record User(String id, String email, String displayName) {
    }

    public record Tenant(String id, String displayName) {
    }
}

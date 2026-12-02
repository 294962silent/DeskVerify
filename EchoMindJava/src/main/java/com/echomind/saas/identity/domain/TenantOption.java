package com.echomind.saas.identity.domain;

public record TenantOption(String id, String displayName) {

    public TenantOption {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("tenant id is required");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("tenant display name is required");
        }
    }
}

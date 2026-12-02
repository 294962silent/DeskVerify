package com.echomind.saas.identity.application;

public final class TenantSelectionRequiredException extends RuntimeException {

    public TenantSelectionRequiredException() {
        super("tenant selection required");
    }
}

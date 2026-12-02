package com.echomind.saas.ratelimit;

import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

public final class RateLimitInterceptor implements HandlerInterceptor {

    private final TenantRateLimiter limiter;

    public RateLimitInterceptor(TenantRateLimiter limiter) {
        this.limiter = Objects.requireNonNull(limiter, "limiter");
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod)) {
            return true;
        }
        if (!HttpMethod.POST.matches(request.getMethod())) {
            return true;
        }
        RateLimitEndpoint endpoint = endpointFor(path(request));
        if (endpoint == null) {
            return true;
        }
        ActorScope actor = currentActor();
        if (actor == null) {
            return true;
        }

        String tenantId = actor.tenantId().value();
        RateLimitDecision decision = limiter.acquire(endpoint, tenantId);
        RateLimitEndpoint rejectedEndpoint = endpoint;
        if (decision.allowed() && endpoint == RateLimitEndpoint.CHAT
                && actor.hasRole(ActorRole.CUSTOMER)
                && !actor.hasRole(ActorRole.SUPPORT_AGENT)
                && !actor.hasRole(ActorRole.TENANT_ADMIN)) {
            String subject = tenantId + ":" + actor.userId().value();
            decision = limiter.acquire(RateLimitEndpoint.CHAT_USER, subject);
            rejectedEndpoint = RateLimitEndpoint.CHAT_USER;
            if (decision.allowed()) {
                decision = limiter.acquire(RateLimitEndpoint.CHAT_DAILY, subject);
                rejectedEndpoint = RateLimitEndpoint.CHAT_DAILY;
            }
        }
        setHeaders(response, decision);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(rejectedEndpoint, tenantId, decision);
        }
        return true;
    }

    private static String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        String path = uri.startsWith(contextPath) ? uri.substring(contextPath.length()) : uri;
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static RateLimitEndpoint endpointFor(String path) {
        return switch (path) {
            case "/chat" -> RateLimitEndpoint.CHAT;
            case "/api/v1/knowledge/search" -> RateLimitEndpoint.SEARCH;
            default -> null;
        };
    }

    private static ActorScope currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        return principal instanceof ActorScope scope ? scope : null;
    }

    private static void setHeaders(HttpServletResponse response, RateLimitDecision decision) {
        response.setHeader("X-RateLimit-Limit", Long.toString(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", Long.toString(decision.remaining()));
        if (decision.degraded()) {
            response.setHeader("X-RateLimit-Degraded", "true");
        }
        if (!decision.allowed()) {
            long retryAfterSeconds = decision.retryAfterSeconds();
            response.setHeader("Retry-After", Long.toString(retryAfterSeconds));
            response.setHeader("X-RateLimit-Reset", Long.toString(retryAfterSeconds));
        }
    }
}

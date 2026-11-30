package com.echomind.saas.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.identity.security.ActorScopeAuthentication;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;

class RateLimitInterceptorTest {

    private final AtomicReference<RateLimitEndpoint> calledEndpoint = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile RateLimitDecision decision = RateLimitDecision.allowed(60, 59, false);
    private final RateLimitInterceptor interceptor = new RateLimitInterceptor((endpoint, tenantId) -> {
        calls.incrementAndGet();
        calledEndpoint.set(endpoint);
        return decision;
    });

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void allowsMappedPostAndSetsHeaders() throws Exception {
        authenticate();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/chat");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, handler())).isTrue();
        assertThat(calledEndpoint.get()).isEqualTo(RateLimitEndpoint.CHAT);
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("60");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("59");
    }

    @Test
    void rejectsWithRetryAfter() throws Exception {
        authenticate();
        decision = new RateLimitDecision(false, 60, 0, 1500, false);
        MockHttpServletRequest request =
                new MockHttpServletRequest("POST", "/api/v1/knowledge/search");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> interceptor.preHandle(request, response, handler()))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(calledEndpoint.get()).isEqualTo(RateLimitEndpoint.SEARCH);
        assertThat(response.getHeader("Retry-After")).isEqualTo("2");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
    }

    @Test
    void ignoresGetRequests() throws Exception {
        authenticate();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/chat");

        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), handler())).isTrue();
        assertThat(calls.get()).isZero();
    }

    @Test
    void ignoresUnmappedPaths() throws Exception {
        authenticate();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/search");

        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), handler())).isTrue();
        assertThat(calls.get()).isZero();
    }

    @Test
    void ignoresUnauthenticatedRequests() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/chat");

        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), handler())).isTrue();
        assertThat(calls.get()).isZero();
    }

    @Test
    void marksDegradedResponses() throws Exception {
        authenticate();
        decision = RateLimitDecision.allowed(20, 19, true);
        MockHttpServletResponse response = new MockHttpServletResponse();

        interceptor.preHandle(new MockHttpServletRequest("POST", "/chat"), response, handler());

        assertThat(response.getHeader("X-RateLimit-Degraded")).isEqualTo("true");
    }

    private static void authenticate() {
        ActorScope scope = new ActorScope(
                new UserId("user-1"),
                new TenantId("tenant-a"),
                Set.of(ActorRole.CUSTOMER),
                Set.of("customer-1"),
                "request-1");
        SecurityContextHolder.getContext().setAuthentication(new ActorScopeAuthentication(scope));
    }

    private static HandlerMethod handler() throws NoSuchMethodException {
        return new HandlerMethod(new DummyController(), DummyController.class.getMethod("handle"));
    }

    static final class DummyController {
        public void handle() {
        }
    }
}

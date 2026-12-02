package com.echomind.saas.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.identity.security.ActorScopeAuthentication;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;

class RateLimitInterceptorTest {

    private final List<RateLimitEndpoint> calledEndpoints = new CopyOnWriteArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile RateLimitDecision decision = RateLimitDecision.allowed(60, 59, false);
    private final RateLimitInterceptor interceptor = new RateLimitInterceptor((endpoint, tenantId) -> {
        calls.incrementAndGet();
        calledEndpoints.add(endpoint);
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
        assertThat(calledEndpoints).containsExactly(
                RateLimitEndpoint.CHAT,
                RateLimitEndpoint.CHAT_USER,
                RateLimitEndpoint.CHAT_DAILY);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("60");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("59");
    }

    @Test
    void supportChatOnlyUsesTenantQuota() throws Exception {
        authenticate(ActorRole.SUPPORT_AGENT);

        interceptor.preHandle(
                new MockHttpServletRequest("POST", "/chat"),
                new MockHttpServletResponse(),
                handler());

        assertThat(calledEndpoints).containsExactly(RateLimitEndpoint.CHAT);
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
        assertThat(calledEndpoints).containsExactly(RateLimitEndpoint.SEARCH);
        assertThat(response.getHeader("Retry-After")).isEqualTo("2");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
    }

    @Test
    void rejectsWhenCustomerBurstQuotaExceeded() throws Exception {
        authenticate();
        RateLimitInterceptor limited = new RateLimitInterceptor((endpoint, tenantId) ->
                endpoint == RateLimitEndpoint.CHAT_USER
                        ? new RateLimitDecision(false, 10, 0, 500, false)
                        : RateLimitDecision.allowed(60, 59, false));
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> limited.preHandle(
                new MockHttpServletRequest("POST", "/chat"), response, handler()))
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("10");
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
        authenticate(ActorRole.CUSTOMER);
    }

    private static void authenticate(ActorRole... roles) {
        ActorScope scope = new ActorScope(
                new UserId("user-1"),
                new TenantId("tenant-a"),
                Set.of(roles),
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

package com.echomind.saas.ratelimit;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.echomind.saas.api.error.GlobalApiExceptionHandler;
import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.identity.security.ActorScopeAuthentication;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

class RateLimitHttpTest {

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new ChatProbeController())
            .addInterceptors(new RateLimitInterceptor(
                    (endpoint, tenantId) -> RateLimitDecision.rejected(2, 1500, false)))
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .build();

    @BeforeEach
    void authenticate() {
        ActorScope scope = new ActorScope(
                new UserId("user-1"),
                new TenantId("tenant-a"),
                Set.of(ActorRole.CUSTOMER),
                Set.of("customer-1"),
                "request-1");
        SecurityContextHolder.getContext().setAuthentication(new ActorScopeAuthentication(scope));
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returnsTooManyRequestsWithRetryAfter() throws Exception {
        mvc.perform(post("/chat"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "2"))
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.retryable").value(true));
    }

    @RestController
    static final class ChatProbeController {

        @PostMapping("/chat")
        String chat() {
            return "ok";
        }
    }
}

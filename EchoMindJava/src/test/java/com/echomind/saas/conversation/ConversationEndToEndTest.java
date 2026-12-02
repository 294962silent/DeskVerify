package com.echomind.saas.conversation;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.echomind.saas.conversation.application.ConversationService;
import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.testsupport.MySqlTestContainers;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles({"anthropic", "demo"})
@Testcontainers(disabledWithoutDocker = true)
class ConversationEndToEndTest {

    private static final String TEST_SECRET =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    @Container
    static final MySQLContainer<?> MYSQL = MySqlTestContainers.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.ai.anthropic.api-key", () -> "test-placeholder");
        registry.add("echomind.security.jwt.hmac-secret", () -> TEST_SECRET);
        registry.add("echomind.rate-limit.enabled", () -> "false");
        registry.add("echomind.storage.data-dir", () -> "target/conversation-e2e/data");
        registry.add("echomind.storage.knowledge-path", () -> "target/conversation-e2e/data/knowledge.json");
        registry.add("echomind.storage.memory-path", () -> "target/conversation-e2e/data/memory.json");
        registry.add("echomind.eval.jobs-path", () -> "target/conversation-e2e/data/eval-jobs.json");
        registry.add("echomind.skills.root-dir", () -> "target/conversation-e2e/skills");
        registry.add("management.health.redis.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ConversationService conversations;

    @Test
    void conversationLifecycleIsOwnerScoped() throws Exception {
        String conversationId = "conv-e2e-" + UUID.randomUUID();
        ActorScope acme = actor("demo-acme-user", "acme");
        conversations.begin(acme, conversationId, "退款进度", "req-1");
        conversations.completeTurn(
                acme,
                conversationId,
                "req-1",
                "请提供订单号，我帮你查询退款进度。",
                "refund",
                "billing",
                List.of(Map.of("citation_id", "c1", "document_title", "Refund Policy")));

        String acmeToken = token("demo-acme-user", "acme");
        mvc.perform(get("/api/v1/conversations")
                        .header("Authorization", "Bearer " + acmeToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].conversation_id").value(conversationId))
                .andExpect(jsonPath("$.items[0].title").value("退款进度"))
                .andExpect(jsonPath("$.items[0].message_count").value(2));

        mvc.perform(get("/api/v1/conversations/{conversationId}/messages", conversationId)
                        .header("Authorization", "Bearer " + acmeToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].role").value("USER"))
                .andExpect(jsonPath("$.items[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.items[1].role").value("ASSISTANT"))
                .andExpect(jsonPath("$.items[1].citations[0].citation_id").value("c1"));

        String globexToken = token("demo-globex-user", "globex");
        mvc.perform(get("/api/v1/conversations/{conversationId}/messages", conversationId)
                        .header("Authorization", "Bearer " + globexToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CONVERSATION_NOT_FOUND"));

        mvc.perform(get("/api/v1/conversations")
                        .header("Authorization", "Bearer " + globexToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        mvc.perform(delete("/api/v1/conversations/{conversationId}", conversationId)
                        .header("Authorization", "Bearer " + acmeToken))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/conversations/{conversationId}/messages", conversationId)
                        .header("Authorization", "Bearer " + acmeToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CONVERSATION_NOT_FOUND"));
    }

    private static ActorScope actor(String userId, String tenantId) {
        return new ActorScope(
                new UserId(userId),
                new TenantId(tenantId),
                Set.of(ActorRole.CUSTOMER),
                Set.of("customer-001"),
                "request-1");
    }

    private static String token(String subject, String tenantId) throws Exception {
        byte[] secret = Base64.getDecoder().decode(TEST_SECRET);
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .issuer("echomind-local")
                .audience(List.of("echomind-api"))
                .issueTime(Date.from(now.minusSeconds(5)))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .subject(subject)
                .claim("tenant_id", tenantId)
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(secret));
        return jwt.serialize();
    }
}

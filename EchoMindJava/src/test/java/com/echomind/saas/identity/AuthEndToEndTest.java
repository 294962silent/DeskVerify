package com.echomind.saas.identity;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.echomind.saas.testsupport.MySqlTestContainers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles({"anthropic", "demo"})
@Testcontainers(disabledWithoutDocker = true)
class AuthEndToEndTest {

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
        registry.add("echomind.storage.data-dir", () -> "target/auth-e2e/data");
        registry.add("echomind.storage.knowledge-path", () -> "target/auth-e2e/data/knowledge.json");
        registry.add("echomind.storage.memory-path", () -> "target/auth-e2e/data/memory.json");
        registry.add("echomind.eval.jobs-path", () -> "target/auth-e2e/data/eval-jobs.json");
        registry.add("echomind.skills.root-dir", () -> "target/auth-e2e/skills");
        registry.add("management.health.redis.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void customerLoginReturnsTokensAndProfile() throws Exception {
        JsonNode session = login("customer@acme.test", "Demo123!");

        String accessToken = session.path("access_token").asText();
        org.assertj.core.api.Assertions.assertThat(accessToken).isNotBlank();
        org.assertj.core.api.Assertions.assertThat(session.path("refresh_token").asText())
                .isNotBlank();
        org.assertj.core.api.Assertions.assertThat(session.path("token_type").asText())
                .isEqualTo("Bearer");
        org.assertj.core.api.Assertions.assertThat(session.path("expires_in").asLong())
                .isEqualTo(900);
        org.assertj.core.api.Assertions.assertThat(session.at("/user/email").asText())
                .isEqualTo("customer@acme.test");
        org.assertj.core.api.Assertions.assertThat(session.at("/tenant/id").asText())
                .isEqualTo("acme");
        org.assertj.core.api.Assertions.assertThat(session.at("/roles/0").asText())
                .isEqualTo("CUSTOMER");
        org.assertj.core.api.Assertions.assertThat(session.at("/customer_ids/0").asText())
                .isEqualTo("customer-001");

        mvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.email").value("customer@acme.test"))
                .andExpect(jsonPath("$.tenant.id").value("acme"))
                .andExpect(jsonPath("$.roles[0]").value("CUSTOMER"));
    }

    @Test
    void adminLoginCarriesTenantAdminRole() throws Exception {
        JsonNode session = login("admin@acme.test", "Demo123!");

        org.assertj.core.api.Assertions.assertThat(session.at("/roles/0").asText())
                .isEqualTo("TENANT_ADMIN");
    }

    @Test
    void refreshRotatesAndRejectsReplay() throws Exception {
        JsonNode session = login("customer@acme.test", "Demo123!");
        String firstRefresh = session.path("refresh_token").asText();

        MvcResult refreshed = mvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refresh_token\":\"" + firstRefresh + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String secondRefresh = objectMapper.readTree(
                        refreshed.getResponse().getContentAsString())
                .path("refresh_token")
                .asText();
        org.assertj.core.api.Assertions.assertThat(secondRefresh).isNotEqualTo(firstRefresh);

        mvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refresh_token\":\"" + firstRefresh + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));

        mvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refresh_token\":\"" + secondRefresh + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));
    }

    @Test
    void logoutRevokesRefreshToken() throws Exception {
        JsonNode session = login("customer@acme.test", "Demo123!");
        String refreshToken = session.path("refresh_token").asText();

        mvc.perform(post("/api/v1/auth/logout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refresh_token\":\"" + refreshToken + "\"}"))
                .andExpect(status().isNoContent());

        mvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refresh_token\":\"" + refreshToken + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));
    }

    @Test
    void wrongPasswordIsRejected() throws Exception {
        mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "customer@acme.test",
                                  "password": "not-the-password"
                                }
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void anonymousProfileRequestIsRejected() throws Exception {
        mvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    private JsonNode login(String email, String password) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "%s"
                                }
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}

package com.echomind.saas.identity.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.echomind.config.EchoMindProperties;
import com.echomind.saas.identity.application.AuthProperties;
import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.identity.security.JwtTokenService.IssuedAccessToken;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

class JwtTokenServiceTest {

    private static final String SECRET =
            Base64.getEncoder().encodeToString(
                    "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Test
    void issuedTokenCarriesActorClaimsAndExpiry() {
        EchoMindProperties properties = new EchoMindProperties();
        properties.getSecurity().getJwt().setIssuer("deskverify-test");
        properties.getSecurity().getJwt().setAudience("deskverify-api");
        AuthProperties authProperties = new AuthProperties();
        authProperties.setAccessTokenTtl(Duration.ofMinutes(15));
        authProperties.validate();
        JwtTokenService service = new JwtTokenService(SECRET, properties, authProperties);

        IssuedAccessToken issued = service.issue(actor(), "customer@acme.test");

        Jwt jwt = decoder().decode(issued.token());
        assertThat(jwt.getSubject()).isEqualTo("user-1");
        assertThat(jwt.getClaimAsString("tenant_id")).isEqualTo("acme");
        assertThat(jwt.getClaimAsString("email")).isEqualTo("customer@acme.test");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("deskverify-test");
        assertThat(jwt.getAudience()).containsExactly("deskverify-api");
        assertThat(jwt.getId()).isNotBlank();
        assertThat(jwt.getExpiresAt()).isAfter(jwt.getIssuedAt());
        assertThat(issued.expiresInSeconds()).isEqualTo(900);
    }

    private static ActorScope actor() {
        return new ActorScope(
                new UserId("user-1"),
                new TenantId("acme"),
                Set.of(ActorRole.CUSTOMER),
                Set.of("customer-001"),
                "request-1");
    }

    private static NimbusJwtDecoder decoder() {
        SecretKey key = new SecretKeySpec(
                Base64.getDecoder().decode(SECRET), "HmacSHA256");
        return NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }
}

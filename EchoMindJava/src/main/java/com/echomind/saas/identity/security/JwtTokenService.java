package com.echomind.saas.identity.security;

import com.echomind.config.EchoMindProperties;
import com.echomind.saas.identity.application.AuthProperties;
import com.echomind.saas.identity.domain.ActorScope;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.proc.SecurityContext;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

@Component
public class JwtTokenService {

    private static final int MINIMUM_HMAC_SECRET_BYTES = 32;

    private final JwtEncoder encoder;
    private final String issuer;
    private final String audience;
    private final AuthProperties authProperties;

    public JwtTokenService(
            @Value("${echomind.security.jwt.hmac-secret}") String encodedSecret,
            EchoMindProperties properties,
            AuthProperties authProperties) {
        byte[] secret = Base64.getDecoder().decode(encodedSecret);
        if (secret.length < MINIMUM_HMAC_SECRET_BYTES) {
            throw new IllegalStateException("JWT HMAC secret must decode to at least 32 bytes");
        }
        SecretKey key = new SecretKeySpec(secret, "HmacSHA256");
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<SecurityContext>(key));
        EchoMindProperties.Jwt jwt = properties.getSecurity().getJwt();
        this.issuer = requireConfigured(jwt.getIssuer(), "JWT issuer");
        this.audience = requireConfigured(jwt.getAudience(), "JWT audience");
        this.authProperties = authProperties;
    }

    public IssuedAccessToken issue(ActorScope actor, String email) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(authProperties.getAccessTokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .audience(List.of(audience))
                .subject(actor.userId().value())
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .claim("tenant_id", actor.tenantId().value())
                .claim("email", email)
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedAccessToken(token, expiresAt, authProperties.getAccessTokenTtl().toSeconds());
    }

    private static String requireConfigured(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(label + " must be configured");
        }
        return value;
    }

    public record IssuedAccessToken(String token, Instant expiresAt, long expiresInSeconds) {
    }
}

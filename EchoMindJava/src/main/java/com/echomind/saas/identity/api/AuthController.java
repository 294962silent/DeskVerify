package com.echomind.saas.identity.api;

import com.echomind.saas.identity.application.AuthProfile;
import com.echomind.saas.identity.application.AuthService;
import com.echomind.saas.identity.application.AuthSession;
import com.echomind.saas.identity.api.AuthResponses.Me;
import com.echomind.saas.identity.api.AuthResponses.Session;
import com.echomind.saas.identity.api.AuthResponses.Tenant;
import com.echomind.saas.identity.api.AuthResponses.User;
import com.echomind.saas.identity.domain.ActorScope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Comparator;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public Session login(
            @Valid @RequestBody AuthLoginRequest request,
            HttpServletRequest httpRequest) {
        return session(authService.login(
                request.email(),
                request.password(),
                request.tenantId(),
                clientIp(httpRequest)));
    }

    @PostMapping("/refresh")
    public Session refresh(@Valid @RequestBody AuthRefreshRequest request) {
        return session(authService.refresh(request.refreshToken()));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody AuthLogoutRequest request) {
        authService.logout(request.refreshToken());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public Me me(@AuthenticationPrincipal ActorScope actor) {
        return me(authService.profile(actor));
    }

    private static Session session(AuthSession session) {
        return new Session(
                session.accessToken().token(),
                session.refreshToken(),
                "Bearer",
                session.accessToken().expiresInSeconds(),
                new User(
                        session.user().id(),
                        session.user().email(),
                        session.user().displayName()),
                new Tenant(
                        session.tenant().id(),
                        session.tenant().displayName()),
                roles(session.actor()),
                customerIds(session.actor()));
    }

    private static Me me(AuthProfile profile) {
        return new Me(
                new User(
                        profile.user().id(),
                        profile.user().email(),
                        profile.user().displayName()),
                new Tenant(
                        profile.tenant().id(),
                        profile.tenant().displayName()),
                roles(profile.actor()),
                customerIds(profile.actor()));
    }

    private static List<String> roles(ActorScope actor) {
        return actor.roles().stream()
                .map(Enum::name)
                .sorted(Comparator.naturalOrder())
                .toList();
    }

    private static List<String> customerIds(ActorScope actor) {
        return actor.customerIds().stream()
                .sorted(Comparator.naturalOrder())
                .toList();
    }

    private static String clientIp(HttpServletRequest request) {
        String value = request.getHeader("X-Real-IP");
        if (value == null || value.isBlank()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                value = forwarded.split(",")[0];
            }
        }
        if (value == null || value.isBlank()) {
            value = request.getRemoteAddr();
        }
        String normalized = value == null ? "" : value.trim();
        if (normalized.length() > 64) {
            normalized = normalized.substring(0, 64);
        }
        return normalized.isBlank() ? "unknown" : normalized;
    }
}

package com.lectometro.readingwrapped.shared;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Emite sesiones anónimas firmadas (Guest UUID firmado y JWT HS256)
 * para evitar fricción de registro en el MVP (BACKEND_SPEC.md - Sección 3).
 */
@RestController
@RequestMapping("/api/v1/auth")
@ConditionalOnProperty(name = "app.api.enabled", havingValue = "true", matchIfMissing = true)
public class AuthController {

    private final UserContextResolver userContextResolver;
    private final long guestTtlSeconds;

    @Autowired
    public AuthController(
            UserContextResolver userContextResolver,
            @Value("${app.security.guest-jwt-ttl-seconds:2592000}") long guestTtlSeconds) {
        this.userContextResolver = userContextResolver;
        this.guestTtlSeconds = guestTtlSeconds > 0 ? guestTtlSeconds : Duration.ofDays(30).toSeconds();
    }

    public record GuestSessionResponse(
            UUID userId,
            String signedGuestId,
            String token,
            long expiresInSeconds,
            Instant expiresAt
    ) {}

    @PostMapping("/guest-session")
    @ResponseStatus(HttpStatus.CREATED)
    public GuestSessionResponse createGuestSession(
            @RequestHeader(value = "X-User-Id", required = false) String xUserId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        UUID userId;
        if (StringUtils.hasText(xUserId) || StringUtils.hasText(authorization)) {
            userId = userContextResolver.resolveUserId(xUserId, authorization);
            if (UserContextResolver.DEFAULT_ANONYMOUS_USER.equals(userId)) {
                userId = UUID.randomUUID();
            }
        } else {
            userId = UUID.randomUUID();
        }

        String signedGuestId = userContextResolver.createSignedGuestSession(userId);
        String jwtToken = userContextResolver.createSignedJwt(userId, guestTtlSeconds);
        Instant expiresAt = Instant.now().plusSeconds(guestTtlSeconds);

        return new GuestSessionResponse(
                userId,
                signedGuestId,
                jwtToken,
                guestTtlSeconds,
                expiresAt
        );
    }
}

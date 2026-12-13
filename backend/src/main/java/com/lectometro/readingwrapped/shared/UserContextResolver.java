package com.lectometro.readingwrapped.shared;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class UserContextResolver {

    public static final UUID DEFAULT_ANONYMOUS_USER =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile String configuredJwtSecret = "reading-wrapped-default-hmac-sha256-secret-key-2026";

    public UserContextResolver(
            @Value("${app.security.jwt-secret:reading-wrapped-default-hmac-sha256-secret-key-2026}") String jwtSecret) {
        if (StringUtils.hasText(jwtSecret)) {
            configuredJwtSecret = jwtSecret;
        }
    }

    public static UUID resolveUserId(String xUserIdHeader, String authorizationHeader) {
        return resolveUserId(xUserIdHeader, authorizationHeader, configuredJwtSecret);
    }

    public static UUID resolveUserId(String xUserIdHeader, String authorizationHeader, String secret) {
        if (StringUtils.hasText(authorizationHeader)) {
            String token = authorizationHeader.startsWith("Bearer ")
                    ? authorizationHeader.substring(7).trim()
                    : authorizationHeader.trim();
            if (StringUtils.hasText(token)) {
                return resolveTokenOrSignedSession(token, secret);
            }
        }
        if (StringUtils.hasText(xUserIdHeader)) {
            return resolveTokenOrSignedSession(xUserIdHeader.trim(), secret);
        }
        return DEFAULT_ANONYMOUS_USER;
    }

    /**
     * Soporta:
     * 1. JWT firmado HS256 (header.payload.signature) con verificación HMAC-SHA256 y expiración (exp).
     * 2. Guest UUID firmado (<uuid>.<base64UrlHmacSignature>).
     * 3. Guest UUID plano (para compatibilidad con clientes anónimos y QA Harness).
     */
    public static UUID resolveTokenOrSignedSession(String rawToken, String secret) {
        String[] parts = rawToken.split("\\.");
        if (parts.length == 3) {
            return verifyAndExtractJwtUserId(parts[0], parts[1], parts[2], secret);
        }
        if (parts.length == 2) {
            return verifyAndExtractSignedGuestUuid(parts[0], parts[1], secret);
        }
        return parseOrHashToUuid(rawToken);
    }

    public static String createSignedJwt(UUID userId, long ttlSeconds, String secret) {
        String headerJson = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
        long exp = Instant.now().getEpochSecond() + ttlSeconds;
        String payloadJson = "{\"sub\":\"" + userId + "\",\"exp\":" + exp + "}";

        String encodedHeader = base64UrlEncode(headerJson.getBytes(StandardCharsets.UTF_8));
        String encodedPayload = base64UrlEncode(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = encodedHeader + "." + encodedPayload;
        String signature = computeHmacBase64Url(signingInput, secret);
        return signingInput + "." + signature;
    }

    public static String createSignedGuestSession(UUID userId, String secret) {
        String uuidStr = userId.toString();
        String signature = computeHmacBase64Url(uuidStr, secret);
        return uuidStr + "." + signature;
    }

    public static String createSignedJwt(UUID userId, long ttlSeconds) {
        return createSignedJwt(userId, ttlSeconds, configuredJwtSecret);
    }

    public static String createSignedGuestSession(UUID userId) {
        return createSignedGuestSession(userId, configuredJwtSecret);
    }

    private static UUID verifyAndExtractJwtUserId(
            String headerB64, String payloadB64, String signatureB64, String secret) {
        String signingInput = headerB64 + "." + payloadB64;
        String expectedSig = computeHmacBase64Url(signingInput, secret);
        if (!MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                signatureB64.getBytes(StandardCharsets.UTF_8))) {
            throw new UnauthorizedException("Firma JWT inválida");
        }

        try {
            byte[] payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
            JsonNode payload = MAPPER.readTree(payloadBytes);

            if (payload.hasNonNull("exp")) {
                long exp = payload.get("exp").asLong();
                if (Instant.now().getEpochSecond() > exp) {
                    throw new UnauthorizedException("El token JWT ha expirado");
                }
            }

            String subject = payload.path("sub").asText("");
            if (!StringUtils.hasText(subject)) {
                subject = payload.path("user_id").asText("");
            }
            if (!StringUtils.hasText(subject)) {
                throw new UnauthorizedException("El token JWT no contiene el claim 'sub'");
            }
            return parseOrHashToUuid(subject);
        } catch (UnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new UnauthorizedException("Payload JWT malformado", e);
        }
    }

    private static UUID verifyAndExtractSignedGuestUuid(String uuidPart, String signatureB64, String secret) {
        String expectedSig = computeHmacBase64Url(uuidPart, secret);
        if (!MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                signatureB64.getBytes(StandardCharsets.UTF_8))) {
            throw new UnauthorizedException("Firma de sesión anónima inválida");
        }
        try {
            return UUID.fromString(uuidPart);
        } catch (IllegalArgumentException e) {
            throw new UnauthorizedException("UUID de sesión anónima malformado", e);
        }
    }

    private static String computeHmacBase64Url(String data, String secret) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            SecretKeySpec keySpec = new SecretKeySpec(
                    (StringUtils.hasText(secret) ? secret : configuredJwtSecret).getBytes(StandardCharsets.UTF_8),
                    HMAC_SHA256);
            mac.init(keySpec);
            byte[] rawHmac = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return base64UrlEncode(rawHmac);
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo calcular HMAC-SHA256", e);
        }
    }

    private static String base64UrlEncode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static UUID parseOrHashToUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8));
        }
    }
}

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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class UserContextResolver {

    public static final UUID DEFAULT_ANONYMOUS_USER =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    public static final String DEFAULT_DEV_JWT_SECRET =
            "reading-wrapped-default-hmac-sha256-secret-key-2026";

    private static final int MIN_STRICT_SECRET_BYTES = 32;
    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String jwtSecret;
    private final boolean requireSignedAuth;
    private final OAuth2JwtVerifier oauth2JwtVerifier;

    @Autowired
    public UserContextResolver(
            @Value("${app.security.jwt-secret:" + DEFAULT_DEV_JWT_SECRET + "}") String jwtSecret,
            @Value("${app.security.require-signed-auth:false}") boolean requireSignedAuth,
            OAuth2JwtVerifier oauth2JwtVerifier) {
        String effectiveSecret = StringUtils.hasText(jwtSecret) ? jwtSecret : DEFAULT_DEV_JWT_SECRET;
        if (requireSignedAuth) {
            if (DEFAULT_DEV_JWT_SECRET.equals(effectiveSecret)
                    || effectiveSecret.getBytes(StandardCharsets.UTF_8).length < MIN_STRICT_SECRET_BYTES) {
                throw new IllegalStateException(
                        "En modo seguro (app.security.require-signed-auth=true) debe configurarse "
                                + "un JWT_SECRET propio de al menos 32 bytes.");
            }
        }
        this.jwtSecret = effectiveSecret;
        this.requireSignedAuth = requireSignedAuth;
        this.oauth2JwtVerifier = oauth2JwtVerifier;
    }

    public UserContextResolver(String jwtSecret) {
        this(jwtSecret, false, null);
    }

    public UserContextResolver(String jwtSecret, boolean requireSignedAuth) {
        this(jwtSecret, requireSignedAuth, null);
    }

    public boolean isRequireSignedAuth() {
        return requireSignedAuth;
    }

    public UUID resolveUserId(String xUserIdHeader, String authorizationHeader) {
        return resolveUserIdInternal(
                xUserIdHeader, authorizationHeader, jwtSecret, requireSignedAuth, oauth2JwtVerifier);
    }

    public String createSignedJwt(UUID userId, long ttlSeconds) {
        return createSignedJwt(userId, ttlSeconds, jwtSecret);
    }

    public String createSignedGuestSession(UUID userId) {
        return createSignedGuestSession(userId, jwtSecret);
    }

    /**
     * Helper sin estado para pruebas unitarias o callers que proveen el secreto explícitamente.
     */
    public static UUID resolveUserId(String xUserIdHeader, String authorizationHeader, String secret) {
        return resolveUserIdInternal(xUserIdHeader, authorizationHeader, secret, false, null);
    }

    private static UUID resolveUserIdInternal(
            String xUserIdHeader,
            String authorizationHeader,
            String secret,
            boolean requireSigned,
            OAuth2JwtVerifier oauth2Verifier) {

        if (StringUtils.hasText(authorizationHeader)) {
            String token = authorizationHeader.startsWith("Bearer ")
                    ? authorizationHeader.substring(7).trim()
                    : authorizationHeader.trim();
            if (StringUtils.hasText(token)) {
                return resolveTokenOrSignedSessionInternal(token, secret, requireSigned, oauth2Verifier);
            }
        }
        if (StringUtils.hasText(xUserIdHeader)) {
            return resolveTokenOrSignedSessionInternal(xUserIdHeader.trim(), secret, requireSigned, oauth2Verifier);
        }
        if (requireSigned) {
            throw new UnauthorizedException(
                    "Se requiere autenticación firmada (Authorization: Bearer <jwt> o X-User-Id firmado)");
        }
        return DEFAULT_ANONYMOUS_USER;
    }

    /**
     * Soporta:
     * 1. JWT firmado HS256 (header.payload.signature) con verificación de 'alg', HMAC-SHA256 y expiración (exp).
     * 2. JWT OAuth2/OIDC firmado RS256/RS384/RS512 validado vía JWKS (cuando OAuth2JwtVerifier está habilitado).
     * 3. Guest UUID firmado (<uuid>.<base64UrlHmacSignature>).
     * 4. Guest UUID plano (solo cuando app.security.require-signed-auth=false para desarrollo local/QA).
     */
    public static UUID resolveTokenOrSignedSession(String rawToken, String secret) {
        return resolveTokenOrSignedSessionInternal(rawToken, secret, false, null);
    }

    private static UUID resolveTokenOrSignedSessionInternal(
            String rawToken,
            String secret,
            boolean requireSigned,
            OAuth2JwtVerifier oauth2Verifier) {

        String[] parts = rawToken.split("\\.", -1);
        if (parts.length == 3) {
            return verifyAndExtractJwtUserId(parts[0], parts[1], parts[2], secret, oauth2Verifier);
        }
        if (parts.length == 2) {
            return verifyAndExtractSignedGuestUuid(parts[0], parts[1], secret);
        }
        if (requireSigned) {
            throw new UnauthorizedException(
                    "Sesión no firmada rechazada: se requiere un JWT o Guest UUID firmado");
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

    private static UUID verifyAndExtractJwtUserId(
            String headerB64,
            String payloadB64,
            String signatureB64,
            String secret,
            OAuth2JwtVerifier oauth2Verifier) {

        if (!StringUtils.hasText(headerB64) || !StringUtils.hasText(payloadB64) || !StringUtils.hasText(signatureB64)) {
            throw new UnauthorizedException("Token JWT incompleto o malformado");
        }

        JsonNode header;
        try {
            byte[] headerBytes = Base64.getUrlDecoder().decode(headerB64);
            header = MAPPER.readTree(headerBytes);
        } catch (Exception e) {
            throw new UnauthorizedException("Cabecera JWT malformada", e);
        }

        String alg = header.path("alg").asText("");
        if ("RS256".equals(alg) || "RS384".equals(alg) || "RS512".equals(alg)) {
            if (oauth2Verifier == null || !oauth2Verifier.isEnabled()) {
                throw new UnauthorizedException("Autenticación OAuth2 no está habilitada en este entorno");
            }
            String kid = header.path("kid").asText("");
            return oauth2Verifier.verifyAndExtractUserId(headerB64, payloadB64, signatureB64, alg, kid);
        }

        if (!"HS256".equals(alg)) {
            throw new UnauthorizedException("Algoritmo JWT no soportado: " + (StringUtils.hasText(alg) ? alg : "vacío"));
        }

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
            String effectiveSecret = StringUtils.hasText(secret) ? secret : DEFAULT_DEV_JWT_SECRET;
            Mac mac = Mac.getInstance(HMAC_SHA256);
            SecretKeySpec keySpec = new SecretKeySpec(
                    effectiveSecret.getBytes(StandardCharsets.UTF_8),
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

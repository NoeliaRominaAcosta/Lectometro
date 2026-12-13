package com.lectometro.readingwrapped.shared;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

/**
 * Verificador liviano de tokens JWT OAuth2/OIDC (RS256/RS384/RS512) mediante JWKS público.
 * Compatible con AWS Cognito, Google Identity, Auth0 y Keycloak.
 * Permanece deshabilitado por defecto si no se configura issuer-uri ni jwk-set-uri.
 */
@Component
public class OAuth2JwtVerifier {

    private static final Logger log = LoggerFactory.getLogger(OAuth2JwtVerifier.class);
    private static final long CLOCK_SKEW_SECONDS = 30L;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String issuerUri;
    private final String configuredJwkSetUri;
    private final String expectedAudience;
    private final long jwksCacheTtlSeconds;

    private final Object cacheLock = new Object();
    private volatile String resolvedJwkSetUri;
    private volatile Map<String, PublicKey> cachedKeys = Map.of();
    private volatile Instant cacheExpiresAt = Instant.EPOCH;

    @Autowired
    public OAuth2JwtVerifier(
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper,
            @Value("${app.security.oauth2.issuer-uri:}") String issuerUri,
            @Value("${app.security.oauth2.jwk-set-uri:}") String jwkSetUri,
            @Value("${app.security.oauth2.audience:}") String expectedAudience,
            @Value("${app.security.oauth2.jwks-cache-ttl-seconds:900}") long jwksCacheTtlSeconds) {
        this(
                restClientBuilder.build(),
                objectMapper,
                issuerUri,
                jwkSetUri,
                expectedAudience,
                jwksCacheTtlSeconds
        );
    }

    public OAuth2JwtVerifier(
            RestClient restClient,
            ObjectMapper objectMapper,
            String issuerUri,
            String jwkSetUri,
            String expectedAudience,
            long jwksCacheTtlSeconds) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.issuerUri = trimTrailingSlash(issuerUri);
        this.configuredJwkSetUri = StringUtils.hasText(jwkSetUri) ? jwkSetUri.trim() : "";
        this.expectedAudience = StringUtils.hasText(expectedAudience) ? expectedAudience.trim() : "";
        this.jwksCacheTtlSeconds = jwksCacheTtlSeconds > 0 ? jwksCacheTtlSeconds : 900L;
        this.resolvedJwkSetUri = this.configuredJwkSetUri;
    }

    public boolean isEnabled() {
        return StringUtils.hasText(configuredJwkSetUri) || StringUtils.hasText(issuerUri);
    }

    public UUID verifyAndExtractUserId(
            String headerB64,
            String payloadB64,
            String signatureB64,
            String alg,
            String kid) {

        if (!isEnabled()) {
            throw new UnauthorizedException("Autenticación OAuth2 no está habilitada en este entorno");
        }

        String jcaAlgorithm = mapJwtAlgToJca(alg);
        PublicKey publicKey = resolvePublicKey(kid);

        verifyRsaSignature(headerB64 + "." + payloadB64, signatureB64, jcaAlgorithm, publicKey);

        try {
            byte[] payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
            JsonNode payload = objectMapper.readTree(payloadBytes);

            long nowEpoch = Instant.now().getEpochSecond();
            if (payload.hasNonNull("exp")) {
                long exp = payload.get("exp").asLong();
                if (nowEpoch - CLOCK_SKEW_SECONDS > exp) {
                    throw new UnauthorizedException("El token JWT OAuth2 ha expirado");
                }
            } else {
                throw new UnauthorizedException("El token JWT OAuth2 no contiene el claim 'exp'");
            }

            if (payload.hasNonNull("nbf")) {
                long nbf = payload.get("nbf").asLong();
                if (nowEpoch + CLOCK_SKEW_SECONDS < nbf) {
                    throw new UnauthorizedException("El token JWT OAuth2 aún no es válido");
                }
            }

            if (StringUtils.hasText(issuerUri)) {
                String tokenIss = trimTrailingSlash(payload.path("iss").asText(""));
                if (!issuerUri.equals(tokenIss)) {
                    throw new UnauthorizedException("Emisor (iss) del token JWT OAuth2 no autorizado");
                }
            }

            if (StringUtils.hasText(expectedAudience) && !matchesAudience(payload.path("aud"), expectedAudience)) {
                throw new UnauthorizedException("Audiencia (aud) del token JWT OAuth2 no autorizada");
            }

            String subject = payload.path("sub").asText("");
            if (!StringUtils.hasText(subject)) {
                subject = payload.path("user_id").asText("");
            }
            if (!StringUtils.hasText(subject)) {
                throw new UnauthorizedException("El token JWT OAuth2 no contiene el claim 'sub'");
            }

            return UserContextResolver.parseOrHashToUuid(subject);
        } catch (UnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new UnauthorizedException("Payload JWT OAuth2 malformado", e);
        }
    }

    private PublicKey resolvePublicKey(String kid) {
        Map<String, PublicKey> keys = getJwks(false);
        PublicKey key = findKey(keys, kid);
        if (key != null) {
            return key;
        }
        // Rotación de claves: refrescamos una vez si el kid no estaba en caché
        keys = getJwks(true);
        key = findKey(keys, kid);
        if (key == null) {
            throw new UnauthorizedException("Clave pública JWKS no encontrada para el token");
        }
        return key;
    }

    private PublicKey findKey(Map<String, PublicKey> keys, String kid) {
        if (keys.isEmpty()) {
            return null;
        }
        if (StringUtils.hasText(kid)) {
            return keys.get(kid);
        }
        if (keys.size() == 1) {
            return keys.values().iterator().next();
        }
        return null;
    }

    private Map<String, PublicKey> getJwks(boolean forceRefresh) {
        Instant now = Instant.now();
        if (!forceRefresh && now.isBefore(cacheExpiresAt) && !cachedKeys.isEmpty()) {
            return cachedKeys;
        }
        synchronized (cacheLock) {
            now = Instant.now();
            if (!forceRefresh && now.isBefore(cacheExpiresAt) && !cachedKeys.isEmpty()) {
                return cachedKeys;
            }
            String uri = resolveJwkSetUri();
            Map<String, PublicKey> loaded = fetchJwksFromUri(uri);
            this.cachedKeys = loaded;
            this.cacheExpiresAt = Instant.now().plusSeconds(jwksCacheTtlSeconds);
            return loaded;
        }
    }

    private String resolveJwkSetUri() {
        if (StringUtils.hasText(resolvedJwkSetUri)) {
            return resolvedJwkSetUri;
        }
        String discoveryUrl = issuerUri + "/.well-known/openid-configuration";
        try {
            JsonNode discovery = restClient.get()
                    .uri(discoveryUrl)
                    .retrieve()
                    .body(JsonNode.class);
            String discovered = discovery != null ? discovery.path("jwks_uri").asText("") : "";
            if (!StringUtils.hasText(discovered)) {
                throw new UnauthorizedException("No se encontró 'jwks_uri' en OIDC discovery");
            }
            this.resolvedJwkSetUri = discovered.trim();
            return this.resolvedJwkSetUri;
        } catch (UnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Error consultando OIDC discovery {}: {}", discoveryUrl, e.getMessage());
            throw new UnauthorizedException("No se pudo obtener la configuración OIDC del proveedor", e);
        }
    }

    private Map<String, PublicKey> fetchJwksFromUri(String uri) {
        try {
            JsonNode jwks = restClient.get()
                    .uri(uri)
                    .retrieve()
                    .body(JsonNode.class);
            JsonNode keysNode = jwks != null ? jwks.path("keys") : null;
            if (keysNode == null || !keysNode.isArray()) {
                throw new UnauthorizedException("Respuesta JWKS inválida del proveedor OAuth2");
            }

            Map<String, PublicKey> result = new HashMap<>();
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            int idx = 0;
            for (JsonNode jwk : keysNode) {
                if (!"RSA".equalsIgnoreCase(jwk.path("kty").asText(""))) {
                    continue;
                }
                String n = jwk.path("n").asText("");
                String e = jwk.path("e").asText("");
                if (!StringUtils.hasText(n) || !StringUtils.hasText(e)) {
                    continue;
                }
                BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(n));
                BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(e));
                PublicKey pubKey = keyFactory.generatePublic(new RSAPublicKeySpec(modulus, exponent));
                String kid = jwk.path("kid").asText("");
                result.put(StringUtils.hasText(kid) ? kid : "key-" + idx, pubKey);
                idx++;
            }
            return Map.copyOf(result);
        } catch (UnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Error descargando JWKS desde {}: {}", uri, e.getMessage());
            throw new UnauthorizedException("No se pudieron cargar las claves públicas JWKS", e);
        }
    }

    private static void verifyRsaSignature(
            String signingInput, String signatureB64, String jcaAlgorithm, PublicKey publicKey) {
        try {
            byte[] signatureBytes = Base64.getUrlDecoder().decode(signatureB64);
            Signature verifier = Signature.getInstance(jcaAlgorithm);
            verifier.initVerify(publicKey);
            verifier.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(signatureBytes)) {
                throw new UnauthorizedException("Firma JWT OAuth2 inválida");
            }
        } catch (UnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new UnauthorizedException("Error verificando firma JWT OAuth2", e);
        }
    }

    private static String mapJwtAlgToJca(String alg) {
        return switch (alg) {
            case "RS256" -> "SHA256withRSA";
            case "RS384" -> "SHA384withRSA";
            case "RS512" -> "SHA512withRSA";
            default -> throw new UnauthorizedException("Algoritmo JWT OAuth2 no soportado: " + alg);
        };
    }

    private static boolean matchesAudience(JsonNode audNode, String expectedAud) {
        if (audNode == null || audNode.isMissingNode() || audNode.isNull()) {
            return false;
        }
        if (audNode.isTextual()) {
            return expectedAud.equals(audNode.asText());
        }
        if (audNode.isArray()) {
            for (JsonNode item : audNode) {
                if (item.isTextual() && expectedAud.equals(item.asText())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String trimTrailingSlash(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        return raw.trim().replaceAll("/+$", "");
    }
}

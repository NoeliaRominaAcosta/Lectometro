package com.lectometro.readingwrapped.shared;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.util.StringUtils;

public final class UserContextResolver {

    public static final UUID DEFAULT_ANONYMOUS_USER =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private UserContextResolver() {}

    public static UUID resolveUserId(String xUserIdHeader, String authorizationHeader) {
        if (StringUtils.hasText(xUserIdHeader)) {
            return parseOrHashToUuid(xUserIdHeader.trim());
        }
        if (StringUtils.hasText(authorizationHeader)) {
            String token = authorizationHeader.replace("Bearer ", "").trim();
            if (StringUtils.hasText(token)) {
                return parseOrHashToUuid(token);
            }
        }
        return DEFAULT_ANONYMOUS_USER;
    }

    public static UUID parseOrHashToUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8));
        }
    }
}

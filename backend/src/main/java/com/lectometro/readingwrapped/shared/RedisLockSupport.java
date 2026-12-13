package com.lectometro.readingwrapped.shared;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.util.StringUtils;

/**
 * Utilidad para liberación segura (atómica) de locks distribuidos en Redis mediante script Lua:
 * solo elimina la clave si el valor almacenado coincide con el ownerToken esperado.
 */
public final class RedisLockSupport {

    private static final Logger log = LoggerFactory.getLogger(RedisLockSupport.class);

    private static final DefaultRedisScript<Long> RELEASE_IF_OWNER_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            else
                return 0
            end
            """,
            Long.class
    );

    private RedisLockSupport() {}

    public static boolean releaseIfOwner(StringRedisTemplate redisTemplate, String lockKey, String ownerToken) {
        if (redisTemplate == null || !StringUtils.hasText(lockKey) || !StringUtils.hasText(ownerToken)) {
            return false;
        }
        try {
            Long deleted = redisTemplate.execute(RELEASE_IF_OWNER_SCRIPT, List.of(lockKey), ownerToken);
            return deleted != null && deleted > 0L;
        } catch (Exception e) {
            log.warn("No se pudo liberar lock Redis '{}' de forma segura: {}", lockKey, e.getMessage());
            return false;
        }
    }
}

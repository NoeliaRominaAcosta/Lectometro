package com.lectometro.readingwrapped.catalog;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Worker programado que reintenta periódicamente el enriquecimiento de libros
 * que quedaron en estado PENDING_RETRY (needs_enrichment = true) debido a fallos
 * temporales de OpenLibrary (503, 429, timeout o Circuit Breaker abierto).
 */
@Component
@ConditionalOnProperty(name = "app.worker.enabled", havingValue = "true", matchIfMissing = true)
public class BookEnrichmentRetryWorker {

    private static final Logger log = LoggerFactory.getLogger(BookEnrichmentRetryWorker.class);
    private static final String RETRY_JOB_LOCK_KEY = "catalog:enrichment:retry:lock";
    private static final Duration LOCK_TTL = Duration.ofSeconds(55);

    private final CatalogService catalogService;
    private final StringRedisTemplate redisTemplate;
    private final int batchSize;

    public BookEnrichmentRetryWorker(
            CatalogService catalogService,
            StringRedisTemplate redisTemplate,
            @Value("${app.catalog.enrichment-retry.batch-size:25}") int batchSize) {
        this.catalogService = catalogService;
        this.redisTemplate = redisTemplate;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.catalog.enrichment-retry.fixed-delay-ms:60000}")
    public void runEnrichmentRetryCycle() {
        Boolean acquired = false;
        try {
            acquired = redisTemplate.opsForValue().setIfAbsent(RETRY_JOB_LOCK_KEY, "locked", LOCK_TTL);
        } catch (Exception e) {
            log.warn("No se pudo adquirir lock en Redis para BookEnrichmentRetryWorker: {}", e.getMessage());
            return;
        }

        if (Boolean.FALSE.equals(acquired)) {
            return;
        }

        try {
            catalogService.retryPendingBookEnrichments(batchSize);
        } catch (Exception e) {
            log.warn("Error durante el ciclo de re-enriquecimiento de libros: {}", e.getMessage());
        } finally {
            try {
                redisTemplate.delete(RETRY_JOB_LOCK_KEY);
            } catch (Exception ignored) {
            }
        }
    }
}

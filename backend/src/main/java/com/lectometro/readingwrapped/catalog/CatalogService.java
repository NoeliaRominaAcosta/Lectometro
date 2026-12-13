package com.lectometro.readingwrapped.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lectometro.readingwrapped.analytics.AnalyticsService;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

@Service
public class CatalogService {

    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);
    private static final Duration BOOK_CACHE_TTL = Duration.ofDays(30);
    private static final String BOOK_CACHE_PREFIX = "book:isbn:";

    private final BookJdbcRepository bookRepository;
    private final OpenLibraryClient openLibraryClient;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final S3Presigner s3Presigner;
    private final JdbcTemplate jdbcTemplate;
    private final AnalyticsService analyticsService;

    @Value("${app.aws.s3.assets-bucket:reading-wrapped-assets}")
    private String assetsBucket;

    @Value("${app.aws.s3.public-cdn-base-url:http://localhost:4566/reading-wrapped-assets}")
    private String publicCdnBaseUrl;

    public CatalogService(
            BookJdbcRepository bookRepository,
            OpenLibraryClient openLibraryClient,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            S3Presigner s3Presigner,
            JdbcTemplate jdbcTemplate,
            AnalyticsService analyticsService) {
        this.bookRepository = bookRepository;
        this.openLibraryClient = openLibraryClient;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.s3Presigner = s3Presigner;
        this.jdbcTemplate = jdbcTemplate;
        this.analyticsService = analyticsService;
    }

    /**
     * Flujo Cache-Aside + Enriquecimiento con OpenLibrary (Resilience4j) + Upsert en PostgreSQL.
     */
    public BookDto resolveOrEnrichBook(
            String rawIsbn13,
            String rawIsbn10,
            String title,
            String author,
            Integer csvPages,
            Integer csvPublishYear) {

        String isbn13 = IsbnResolver.resolveIsbn13OrSynthetic(rawIsbn13, rawIsbn10, title, author);
        String cacheKey = BOOK_CACHE_PREFIX + isbn13;

        // 1. Consulta Redis (Cache Hit ~1ms)
        try {
            String cachedJson = redisTemplate.opsForValue().get(cacheKey);
            if (StringUtils.hasText(cachedJson)) {
                return objectMapper.readValue(cachedJson, BookDto.class);
            }
        } catch (Exception e) {
            log.warn("No se pudo leer caché Redis para {}: {}", cacheKey, e.getMessage());
        }

        // 2. Consulta tabla books en PostgreSQL
        Optional<BookDto> existingInDb = bookRepository.findByIsbn13(isbn13);
        boolean wasPendingRetry = existingInDb.isPresent() && existingInDb.get().needsEnrichment();
        if (existingInDb.isPresent()) {
            BookDto found = existingInDb.get();
            // Si el libro ya está enriquecido o es NOT_APPLICABLE (needsEnrichment == false), lo devolvemos y cacheamos.
            // Si está en PENDING_RETRY (needsEnrichment == true), continuamos al paso 3 para reintentar con OpenLibrary.
            if (!found.needsEnrichment()) {
                cacheBookInRedis(cacheKey, found);
                return found;
            }
            log.debug("Libro {} en estado PENDING_RETRY en DB. Reintentando enriquecimiento con OpenLibrary.", isbn13);
        }

        // 3. Cache Miss o PENDING_RETRY: Si es ISBN sintético (SYNTH-*), su estado es NOT_APPLICABLE (no aplica llamada a OpenLibrary)
        OpenLibraryClient.ExternalBookMetadata meta;
        if (IsbnResolver.isSynthetic(isbn13)) {
            meta = new OpenLibraryClient.ExternalBookMetadata(
                    title,
                    null,
                    csvPages != null ? csvPages : 250,
                    List.of("Indie & Editions"),
                    null,
                    csvPublishYear,
                    BookEnrichmentStatus.NOT_APPLICABLE,
                    BookEnrichmentStatus.NOT_APPLICABLE.toNeedsEnrichmentFlag(),
                    "CSV_FALLBACK"
            );
        } else {
            meta = openLibraryClient.fetchByIsbn(isbn13, title, author, csvPages, csvPublishYear);
        }

        BookDto saved = bookRepository.upsertBook(
                isbn13,
                StringUtils.hasText(title) ? title : meta.title(),
                StringUtils.hasText(author) ? author : "Autor Desconocido",
                meta.description(),
                csvPages != null && csvPages > 0 ? csvPages : meta.pageCount(),
                meta.genres(),
                meta.coverUrl(),
                csvPublishYear != null ? csvPublishYear : meta.publishYear(),
                meta.enrichmentStatus().toNeedsEnrichmentFlag(),
                meta.source(),
                null
        );

        // Solo cacheamos en Redis cuando el estado no es PENDING_RETRY (es decir, ENRICHED o NOT_APPLICABLE)
        if (meta.enrichmentStatus() != BookEnrichmentStatus.PENDING_RETRY && !saved.needsEnrichment()) {
            cacheBookInRedis(cacheKey, saved);
        }
        if (wasPendingRetry && meta.enrichmentStatus() == BookEnrichmentStatus.ENRICHED) {
            refreshWrappedForEnrichedBooks(List.of(saved.id()));
        }
        return saved;
    }

    /**
     * Reintenta enriquecer un lote de libros con needs_enrichment = true (PENDING_RETRY).
     * Respeta la máquina de estados BookEnrichmentStatus:
     * - Si OpenLibrary responde con datos -> transiciona a ENRICHED (needs_enrichment = false) y calienta Redis.
     * - Si OpenLibrary devuelve 404 / {} o el ISBN es SYNTH-* -> transiciona a NOT_APPLICABLE (needs_enrichment = false) y calienta Redis.
     * - Si OpenLibrary sigue caído (503/429/CircuitBreaker OPEN) -> permanece en PENDING_RETRY (needs_enrichment = true).
     *
     * @param batchSize cantidad máxima de libros a procesar en esta corrida
     * @return cantidad de libros que salieron de PENDING_RETRY (pasaron a ENRICHED o NOT_APPLICABLE)
     */
    public int retryPendingBookEnrichments(int batchSize) {
        List<BookDto> pendingBooks = bookRepository.findBooksNeedingEnrichment(batchSize);
        if (pendingBooks.isEmpty()) {
            return 0;
        }

        int resolvedCount = 0;
        List<UUID> newlyEnrichedBookIds = new ArrayList<>();
        for (BookDto pending : pendingBooks) {
            BookEnrichmentStatus currentStatus = BookEnrichmentStatus.fromBookState(
                    pending.isbn13(), pending.needsEnrichment(), pending.source());

            OpenLibraryClient.ExternalBookMetadata meta;
            if (IsbnResolver.isSynthetic(pending.isbn13())) {
                meta = new OpenLibraryClient.ExternalBookMetadata(
                        pending.title(),
                        pending.description(),
                        pending.pageCount() != null ? pending.pageCount() : 250,
                        pending.genres() != null && !pending.genres().isEmpty() ? pending.genres() : List.of("Indie & Editions"),
                        pending.coverUrl(),
                        pending.publishYear(),
                        BookEnrichmentStatus.NOT_APPLICABLE,
                        BookEnrichmentStatus.NOT_APPLICABLE.toNeedsEnrichmentFlag(),
                        "CSV_FALLBACK"
                );
            } else {
                meta = openLibraryClient.fetchByIsbn(
                        pending.isbn13(),
                        pending.title(),
                        pending.author(),
                        pending.pageCount(),
                        pending.publishYear()
                );
            }

            BookEnrichmentStatus nextStatus = meta.enrichmentStatus();
            if (!currentStatus.canTransitionTo(nextStatus)) {
                continue;
            }

            // Si sigue en PENDING_RETRY por fallo temporal o Circuit Breaker abierto, registramos el intento
            // para mover el libro al final de la cola y evitar starvation sobre el resto.
            if (nextStatus == BookEnrichmentStatus.PENDING_RETRY) {
                bookRepository.recordEnrichmentRetryAttempt(pending.id());
                continue;
            }

            BookDto updated = bookRepository.upsertBook(
                    pending.isbn13(),
                    StringUtils.hasText(pending.title()) ? pending.title() : meta.title(),
                    StringUtils.hasText(pending.author()) ? pending.author() : "Autor Desconocido",
                    meta.description(),
                    meta.pageCount() != null ? meta.pageCount() : pending.pageCount(),
                    meta.genres(),
                    meta.coverUrl(),
                    meta.publishYear() != null ? meta.publishYear() : pending.publishYear(),
                    nextStatus.toNeedsEnrichmentFlag(),
                    meta.source(),
                    pending.createdByUserId()
            );

            cacheBookInRedis(BOOK_CACHE_PREFIX + updated.isbn13(), updated);
            if (nextStatus == BookEnrichmentStatus.ENRICHED) {
                newlyEnrichedBookIds.add(updated.id());
            }
            resolvedCount++;
        }

        if (!newlyEnrichedBookIds.isEmpty()) {
            refreshWrappedForEnrichedBooks(newlyEnrichedBookIds);
        }

        if (resolvedCount > 0) {
            log.info("Job de re-enriquecimiento completado: {}/{} libros salieron de PENDING_RETRY.",
                    resolvedCount, pendingBooks.size());
        }
        return resolvedCount;
    }

    private void refreshWrappedForEnrichedBooks(List<UUID> enrichedBookIds) {
        if (analyticsService == null || enrichedBookIds == null || enrichedBookIds.isEmpty()) {
            return;
        }
        Set<BookJdbcRepository.UserYear> affectedUserYears = new LinkedHashSet<>();
        for (UUID bookId : enrichedBookIds) {
            try {
                affectedUserYears.addAll(bookRepository.findAffectedUserYearsByBookId(bookId));
            } catch (Exception e) {
                log.warn("No se pudieron consultar lecturas afectadas para bookId={}: {}", bookId, e.getMessage());
            }
        }
        for (BookJdbcRepository.UserYear target : affectedUserYears) {
            analyticsService.invalidateUserWrappedCache(target.userId(), target.year());
            analyticsService.recalculateAndCacheWrappedAsync(target.userId(), target.year());
        }
    }

    public List<BookDto> searchBooks(String query) {
        return bookRepository.searchByTitleOrAuthor(query, 20);
    }

    public record CoverUploadUrlResponse(
            String uploadUrl,
            String publicCoverUrl,
            int expiresInSeconds
    ) {}

    public CoverUploadUrlResponse generateCoverUploadUrl(String contentType, long fileSizeBytes) {
        return generateCoverUploadUrl(null, contentType, fileSizeBytes);
    }

    public CoverUploadUrlResponse generateCoverUploadUrl(String bookId, String contentType, long fileSizeBytes) {
        List<String> allowedTypes = List.of("image/webp", "image/jpeg", "image/png");
        if (!allowedTypes.contains(contentType)) {
            throw new IllegalArgumentException("Tipo de imagen no permitido: " + contentType);
        }
        if (fileSizeBytes <= 0 || fileSizeBytes > 1_048_576L) {
            throw new IllegalArgumentException("El tamaño de la portada no puede superar 1 MB");
        }

        String sanitizedBookId = StringUtils.hasText(bookId)
                ? bookId.trim().replaceAll("[^a-zA-Z0-9_-]", "")
                : "";
        String resolvedBookId = StringUtils.hasText(sanitizedBookId)
                ? sanitizedBookId
                : UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String extension = switch (contentType) {
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            default -> ".webp";
        };
        String coverKey = "covers/" + resolvedBookId + extension;

        PutObjectRequest objectRequest = PutObjectRequest.builder()
                .bucket(assetsBucket)
                .key(coverKey)
                .contentType(contentType)
                .contentLength(fileSizeBytes)
                .build();

        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(300))
                .putObjectRequest(objectRequest)
                .build();

        PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(presignRequest);
        String publicUrl = publicCdnBaseUrl.replaceAll("/+$", "") + "/" + coverKey;

        return new CoverUploadUrlResponse(presigned.url().toString(), publicUrl, 300);
    }

    @Transactional
    public BookDto createCommunityBook(UUID userId, CatalogController.CreateCommunityBookRequest req) {
        String isbn13 = IsbnResolver.resolveIsbn13OrSynthetic(req.isbn(), null, req.title(), req.author());

        String normalizedCoverUrl = StringUtils.hasText(req.coverUrl()) ? req.coverUrl().trim() : null;

        BookDto saved = bookRepository.upsertBook(
                isbn13,
                req.title().trim(),
                req.author().trim(),
                req.description(),
                req.pageCount(),
                req.genres() != null && !req.genres().isEmpty() ? req.genres() : List.of("Fiction"),
                normalizedCoverUrl,
                req.publishYear(),
                false,
                "COMMUNITY",
                userId
        );

        cacheBookInRedis(BOOK_CACHE_PREFIX + isbn13, saved);

        if (req.markAsRead() != null && Boolean.TRUE.equals(req.markAsRead().enabled())) {
            LocalDate dateRead = req.markAsRead().dateRead() != null
                    ? req.markAsRead().dateRead()
                    : LocalDate.now();
            Integer rating = req.markAsRead().userRating() != null
                    ? Math.max(1, Math.min(5, req.markAsRead().userRating()))
                    : null;

            jdbcTemplate.update(
                    """
                    INSERT INTO user_reads (id, user_id, book_id, date_read, user_rating, pages_read)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (user_id, book_id, date_read) DO UPDATE SET
                        user_rating = COALESCE(EXCLUDED.user_rating, user_reads.user_rating),
                        pages_read = COALESCE(EXCLUDED.pages_read, user_reads.pages_read)
                    """,
                    UUID.randomUUID(),
                    userId,
                    saved.id(),
                    java.sql.Date.valueOf(dateRead),
                    rating,
                    saved.pageCount()
            );

            int targetYear = dateRead.getYear();
            Runnable triggerWrappedRefresh = () -> {
                analyticsService.invalidateUserWrappedCache(userId, targetYear);
                analyticsService.recalculateAndCacheWrappedAsync(userId, targetYear);
            };
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        triggerWrappedRefresh.run();
                    }
                });
            } else {
                triggerWrappedRefresh.run();
            }
        }

        return saved;
    }

    private void cacheBookInRedis(String cacheKey, BookDto book) {
        try {
            String json = objectMapper.writeValueAsString(book);
            redisTemplate.opsForValue().set(cacheKey, json, BOOK_CACHE_TTL);
        } catch (Exception e) {
            log.warn("No se pudo escribir en Redis para {}: {}", cacheKey, e.getMessage());
        }
    }
}

package com.lectometro.readingwrapped.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lectometro.readingwrapped.analytics.AnalyticsService;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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
        if (existingInDb.isPresent()) {
            BookDto found = existingInDb.get();
            cacheBookInRedis(cacheKey, found);
            return found;
        }

        // 3. Cache Miss: Si es ISBN sintético (SYNTH-*), su estado es NOT_APPLICABLE (no aplica llamada a OpenLibrary)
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
        return saved;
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

        String resolvedBookId = StringUtils.hasText(bookId)
                ? bookId.trim().replaceAll("[^a-zA-Z0-9_-]", "")
                : UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        // Sección 3.5.2 de BACKEND_SPEC.md: covers/{bookId}.webp
        String coverKey = "covers/" + resolvedBookId + ".webp";

        PutObjectRequest objectRequest = PutObjectRequest.builder()
                .bucket(assetsBucket)
                .key(coverKey)
                .contentType(contentType)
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

        BookDto saved = bookRepository.upsertBook(
                isbn13,
                req.title().trim(),
                req.author().trim(),
                req.description(),
                req.pageCount(),
                req.genres() != null && !req.genres().isEmpty() ? req.genres() : List.of("Fiction"),
                req.coverUrl(),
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

            analyticsService.invalidateUserWrappedCache(userId, dateRead.getYear());
            analyticsService.recalculateAndCacheWrappedAsync(userId, dateRead.getYear());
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

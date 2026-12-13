package com.lectometro.readingwrapped.analytics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lectometro.readingwrapped.shared.ResourceNotFoundException;
import java.security.SecureRandom;
import java.sql.Array;
import java.time.Duration;
import java.time.LocalDate;
import java.time.Month;
import java.time.Year;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class AnalyticsService {

    private static final Logger log = LoggerFactory.getLogger(AnalyticsService.class);
    private static final Duration WRAPPED_CACHE_TTL = Duration.ofHours(24);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${app.share.public-base-url:http://localhost:5173}")
    private String publicShareBaseUrl;

    public AnalyticsService(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    private record ReadRow(
            String title,
            String author,
            int pages,
            String coverUrl,
            List<String> genres,
            LocalDate dateRead,
            Integer userRating
    ) {}

    @Async
    public void recalculateAndCacheWrappedAsync(UUID userId, int year) {
        recalculateAndCacheWrapped(userId, year);
    }

    public void invalidateUserWrappedCache(UUID userId, int year) {
        try {
            redisTemplate.delete(buildUserWrappedCacheKey(userId, year));
            if (jdbcTemplate != null) {
                findExistingShareToken(userId, year)
                        .ifPresent(token -> redisTemplate.delete(buildShareCacheKey(token)));
            }
        } catch (Exception e) {
            log.warn("No se pudo invalidar caché Redis wrapped:{}:{}: {}", userId, year, e.getMessage());
        }
    }

    @Transactional
    public WrappedPayload recalculateAndCacheWrapped(UUID userId, int year) {
        LocalDate start = LocalDate.of(year, 1, 1);
        LocalDate end = LocalDate.of(year, 12, 31);

        List<ReadRow> rows = jdbcTemplate.query(
                """
                SELECT b.title, b.author, COALESCE(ur.pages_read, b.page_count, 250) AS pages,
                       b.cover_url, b.genres, ur.date_read, ur.user_rating
                FROM user_reads ur
                JOIN books b ON b.id = ur.book_id
                WHERE ur.user_id = ? AND ur.date_read BETWEEN ? AND ?
                ORDER BY ur.date_read ASC
                """,
                (rs, rowNum) -> {
                    Array genresArr = rs.getArray("genres");
                    List<String> genres = List.of("Fiction");
                    if (genresArr != null) {
                        String[] raw = (String[]) genresArr.getArray();
                        if (raw != null && raw.length > 0) {
                            genres = Arrays.asList(raw);
                        }
                    }
                    return new ReadRow(
                            rs.getString("title"),
                            rs.getString("author"),
                            rs.getInt("pages"),
                            rs.getString("cover_url"),
                            genres,
                            rs.getDate("date_read").toLocalDate(),
                            rs.getObject("user_rating") != null ? rs.getInt("user_rating") : null
                    );
                },
                userId,
                java.sql.Date.valueOf(start),
                java.sql.Date.valueOf(end)
        );

        String shareToken = findExistingShareToken(userId, year)
                .orElseGet(() -> generateShareToken(year));

        WrappedPayload payload = computeMetricsPayload(userId, year, shareToken, rows);

        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.error("Error serializando wrapped_snapshots para user={} year={}", userId, year, e);
            throw new IllegalStateException("No se pudo serializar el snapshot del Wrapped", e);
        }

        jdbcTemplate.update(
                """
                INSERT INTO wrapped_snapshots (id, user_id, year, share_token, metrics_payload, updated_at)
                VALUES (?, ?, ?, ?, ?::jsonb, CURRENT_TIMESTAMP)
                ON CONFLICT (user_id, year) DO UPDATE SET
                    metrics_payload = EXCLUDED.metrics_payload,
                    updated_at = CURRENT_TIMESTAMP
                """,
                UUID.randomUUID(),
                userId,
                year,
                shareToken,
                payloadJson
        );

        cacheSnapshotInRedis(userId, year, shareToken, payloadJson);

        return payload;
    }

    public WrappedPayload getWrappedForUserAndYear(UUID userId, int year) {
        String cacheKey = buildUserWrappedCacheKey(userId, year);
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (StringUtils.hasText(cached)) {
                return objectMapper.readValue(cached, WrappedPayload.class);
            }
        } catch (Exception e) {
            log.warn("Fallo leyendo caché Redis {}: {}", cacheKey, e.getMessage());
        }

        List<String> dbPayloads = jdbcTemplate.query(
                "SELECT metrics_payload::text FROM wrapped_snapshots WHERE user_id = ? AND year = ?",
                (rs, rowNum) -> rs.getString(1),
                userId, year
        );

        if (!dbPayloads.isEmpty()) {
            try {
                WrappedPayload payload = objectMapper.readValue(dbPayloads.getFirst(), WrappedPayload.class);
                cacheSnapshotInRedis(userId, year, payload.shareToken(), dbPayloads.getFirst());
                return payload;
            } catch (Exception e) {
                log.warn("Error deserializando wrapped_snapshots desde DB", e);
            }
        }

        // Si existen lecturas para ese año pero aún no se calculó el snapshot, lo calculamos al vuelo
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_reads WHERE user_id = ? AND EXTRACT(YEAR FROM date_read) = ?",
                Integer.class,
                userId, year
        );
        if (count != null && count > 0) {
            return recalculateAndCacheWrapped(userId, year);
        }

        throw new ResourceNotFoundException(
                "No existen lecturas registradas ni Wrapped disponible para el año " + year);
    }

    public WrappedPayload getWrappedByShareToken(String shareToken) {
        String shareCacheKey = buildShareCacheKey(shareToken);
        try {
            String cached = redisTemplate.opsForValue().get(shareCacheKey);
            if (StringUtils.hasText(cached)) {
                return objectMapper.readValue(cached, WrappedPayload.class);
            }
        } catch (Exception e) {
            log.warn("Fallo leyendo caché Redis share {}: {}", shareCacheKey, e.getMessage());
        }

        List<String> dbPayloads = jdbcTemplate.query(
                "SELECT metrics_payload::text FROM wrapped_snapshots WHERE share_token = ?",
                (rs, rowNum) -> rs.getString(1),
                shareToken
        );

        if (dbPayloads.isEmpty()) {
            throw new ResourceNotFoundException("Enlace compartido no encontrado o expirado: " + shareToken);
        }

        try {
            String json = dbPayloads.getFirst();
            WrappedPayload payload = objectMapper.readValue(json, WrappedPayload.class);
            cacheSnapshotInRedis(payload.userId(), payload.year(), shareToken, json);
            return payload;
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo leer el snapshot compartido", e);
        }
    }

    public record ShareLinkResponse(String shareUrl, String shareToken) {}

    public ShareLinkResponse createOrGetShareLink(UUID userId, int year) {
        WrappedPayload payload = getWrappedForUserAndYear(userId, year);
        String shareUrl = publicShareBaseUrl.replaceAll("/+$", "") + "/share/" + payload.shareToken();
        return new ShareLinkResponse(shareUrl, payload.shareToken());
    }

    private WrappedPayload computeMetricsPayload(
            UUID userId,
            int year,
            String shareToken,
            List<ReadRow> rows) {

        int totalBooks = rows.size();
        int totalPages = rows.stream().mapToInt(ReadRow::pages).sum();
        double daysInYear = Year.of(year).length();
        double avgPagesPerDay = Math.round((totalPages / daysInYear) * 10.0) / 10.0;

        double avgRating = rows.stream()
                .filter(r -> r.userRating() != null && r.userRating() > 0)
                .mapToInt(ReadRow::userRating)
                .average()
                .orElse(0.0);
        avgRating = Math.round(avgRating * 100.0) / 100.0;

        WrappedPayload.BookExtreme longestBook = rows.stream()
                .max(Comparator.comparingInt(ReadRow::pages))
                .map(r -> new WrappedPayload.BookExtreme(r.title(), r.author(), r.pages(), r.coverUrl()))
                .orElse(null);

        WrappedPayload.BookExtreme shortestBook = rows.stream()
                .min(Comparator.comparingInt(ReadRow::pages))
                .map(r -> new WrappedPayload.BookExtreme(r.title(), r.author(), r.pages(), r.coverUrl()))
                .orElse(null);

        // Estacionalidad (12 meses)
        int[] monthlyCounts = new int[12];
        for (ReadRow r : rows) {
            int monthIdx = r.dateRead().getMonthValue() - 1;
            monthlyCounts[monthIdx]++;
        }

        int topMonthIdx = 0;
        int maxMonthCount = -1;
        int currentStreak = 0;
        int longestStreak = 0;
        List<Integer> booksPerMonth = new ArrayList<>(12);

        for (int i = 0; i < 12; i++) {
            int c = monthlyCounts[i];
            booksPerMonth.add(c);
            if (c > maxMonthCount) {
                maxMonthCount = c;
                topMonthIdx = i;
            }
            if (c > 0) {
                currentStreak++;
                if (currentStreak > longestStreak) {
                    longestStreak = currentStreak;
                }
            } else {
                currentStreak = 0;
            }
        }
        String topMonthName = Month.of(topMonthIdx + 1).name();

        // Top Géneros (deduplicados por libro para no inflar porcentajes)
        Map<String, Integer> genreCounts = new HashMap<>();
        for (ReadRow r : rows) {
            List<String> gList = (r.genres() == null || r.genres().isEmpty()) ? List.of("Fiction") : r.genres();
            for (String g : new HashSet<>(gList)) {
                genreCounts.merge(g, 1, Integer::sum);
            }
        }

        List<WrappedPayload.GenreStat> topGenres = genreCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(5)
                .map(e -> {
                    double pct = totalBooks > 0
                            ? Math.round((e.getValue() * 1000.0) / totalBooks) / 10.0
                            : 0.0;
                    return new WrappedPayload.GenreStat(e.getKey(), e.getValue(), pct);
                })
                .toList();

        // Top Autores
        Map<String, int[]> authorStats = new HashMap<>(); // [booksRead, totalPages]
        for (ReadRow r : rows) {
            authorStats.computeIfAbsent(r.author(), k -> new int[2]);
            authorStats.get(r.author())[0] += 1;
            authorStats.get(r.author())[1] += r.pages();
        }

        List<WrappedPayload.AuthorStat> topAuthors = authorStats.entrySet().stream()
                .sorted((a, b) -> {
                    int cmp = Integer.compare(b.getValue()[0], a.getValue()[0]);
                    return cmp != 0 ? cmp : Integer.compare(b.getValue()[1], a.getValue()[1]);
                })
                .limit(5)
                .map(e -> new WrappedPayload.AuthorStat(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .toList();

        // Reglas determinísticas del Arquetipo Lector (Orden estricto 1 a 6 de BACKEND_SPEC.md)
        WrappedPayload.ArchetypeMetrics archetype = evaluateArchetype(
                totalBooks, totalPages, avgRating, topGenres, topAuthors);

        return new WrappedPayload(
                userId,
                year,
                shareToken,
                new WrappedPayload.SummaryMetrics(
                        totalBooks, totalPages, avgPagesPerDay, avgRating, longestBook, shortestBook),
                new WrappedPayload.SeasonalityMetrics(topMonthName, booksPerMonth, longestStreak),
                new WrappedPayload.PreferencesMetrics(topGenres, topAuthors),
                archetype
        );
    }

    private WrappedPayload.ArchetypeMetrics evaluateArchetype(
            int totalBooks,
            int totalPages,
            double avgRating,
            List<WrappedPayload.GenreStat> topGenres,
            List<WrappedPayload.AuthorStat> topAuthors) {

        double avgPagesPerBook = totalBooks > 0 ? (double) totalPages / totalBooks : 0.0;

        // 1. TOME_DEVOURER: totalPages / totalBooks >= 500 y totalBooks >= 10
        if (totalBooks >= 10 && avgPagesPerBook >= 500.0) {
            return new WrappedPayload.ArchetypeMetrics(
                    "TOME_DEVOURER",
                    "Devorador de Tochos Épicos",
                    "Tus lecturas promedian " + Math.round(avgPagesPerBook) + " páginas por libro. No le temes a las sagas monumentales."
            );
        }

        // 2. SPRINTER_READER: totalBooks >= 50 y totalPages / totalBooks < 280
        if (totalBooks >= 50 && avgPagesPerBook < 280.0) {
            return new WrappedPayload.ArchetypeMetrics(
                    "SPRINTER_READER",
                    "Velocista Literario",
                    "Completaste " + totalBooks + " libros este año a un ritmo vertiginoso."
            );
        }

        // 3. GENRE_SPECIALIST: topGenre.percentage >= 60.0
        if (!topGenres.isEmpty() && topGenres.getFirst().percentage() >= 60.0) {
            WrappedPayload.GenreStat top = topGenres.getFirst();
            return new WrappedPayload.ArchetypeMetrics(
                    "GENRE_SPECIALIST",
                    "Maestro Absoluto de " + top.genre(),
                    "El " + top.percentage() + "% de tus lecturas pertenecieron a tu género predilecto: " + top.genre() + "."
            );
        }

        // 4. AUTHOR_LOYALIST: topAuthor.booksRead >= 5
        if (!topAuthors.isEmpty() && topAuthors.getFirst().booksRead() >= 5) {
            WrappedPayload.AuthorStat topA = topAuthors.getFirst();
            return new WrappedPayload.ArchetypeMetrics(
                    "AUTHOR_LOYALIST",
                    "Fan Incondicional de " + topA.author(),
                    "Leíste " + topA.booksRead() + " obras (" + topA.totalPages() + " páginas) de " + topA.author() + " en un solo año."
            );
        }

        // 5. HARSH_CRITIC: averageRatingGiven <= 2.8 (cuando calificó al menos un libro)
        if (avgRating > 0.0 && avgRating <= 2.8) {
            return new WrappedPayload.ArchetypeMetrics(
                    "HARSH_CRITIC",
                    "Crítico Implacable",
                    "Con un promedio de " + avgRating + " estrellas, muy pocos libros logran impresionarte."
            );
        }

        // 6. ECLECTIC_EXPLORER (Default)
        return new WrappedPayload.ArchetypeMetrics(
                "ECLECTIC_EXPLORER",
                "Explorador Ecléctico",
                "Navegaste por múltiples géneros, autores y estilos sin atarte a una sola fórmula."
        );
    }

    private Optional<String> findExistingShareToken(UUID userId, int year) {
        List<String> tokens = jdbcTemplate.query(
                "SELECT share_token FROM wrapped_snapshots WHERE user_id = ? AND year = ?",
                (rs, rowNum) -> rs.getString(1),
                userId, year
        );
        return tokens.stream().findFirst();
    }

    private String generateShareToken(int year) {
        byte[] bytes = new byte[6];
        SECURE_RANDOM.nextBytes(bytes);
        return "rw_" + year + "_" + HexFormat.of().formatHex(bytes);
    }

    private void cacheSnapshotInRedis(UUID userId, int year, String shareToken, String payloadJson) {
        try {
            redisTemplate.opsForValue().set(buildUserWrappedCacheKey(userId, year), payloadJson, WRAPPED_CACHE_TTL);
            redisTemplate.opsForValue().set(buildShareCacheKey(shareToken), payloadJson, WRAPPED_CACHE_TTL);
        } catch (Exception e) {
            log.warn("No se pudo calentar caché Redis del Wrapped: {}", e.getMessage());
        }
    }

    private String buildUserWrappedCacheKey(UUID userId, int year) {
        return "wrapped:" + userId + ":" + year;
    }

    private String buildShareCacheKey(String shareToken) {
        return "wrapped:share:" + shareToken;
    }
}

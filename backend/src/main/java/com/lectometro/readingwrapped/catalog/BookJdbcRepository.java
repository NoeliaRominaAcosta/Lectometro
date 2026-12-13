package com.lectometro.readingwrapped.catalog;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class BookJdbcRepository {

    private final JdbcTemplate jdbcTemplate;

    public BookJdbcRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static final RowMapper<BookDto> BOOK_ROW_MAPPER = new RowMapper<>() {
        @Override
        public BookDto mapRow(ResultSet rs, int rowNum) throws SQLException {
            Array genresArray = rs.getArray("genres");
            List<String> genres = List.of();
            if (genresArray != null) {
                String[] raw = (String[]) genresArray.getArray();
                if (raw != null) {
                    genres = Arrays.asList(raw);
                }
            }
            Timestamp createdTs = rs.getTimestamp("created_at");
            return new BookDto(
                    rs.getObject("id", UUID.class),
                    rs.getString("isbn13"),
                    rs.getString("title"),
                    rs.getString("author"),
                    rs.getString("description"),
                    rs.getObject("page_count") != null ? rs.getInt("page_count") : null,
                    genres,
                    rs.getString("cover_url"),
                    rs.getObject("publish_year") != null ? rs.getInt("publish_year") : null,
                    rs.getBoolean("needs_enrichment"),
                    rs.getString("source"),
                    rs.getObject("created_by_user_id", UUID.class),
                    createdTs != null ? createdTs.toInstant() : Instant.now()
            );
        }
    };

    public Optional<BookDto> findByIsbn13(String isbn13) {
        List<BookDto> list = jdbcTemplate.query(
                "SELECT * FROM books WHERE isbn13 = ?",
                BOOK_ROW_MAPPER,
                isbn13
        );
        return list.stream().findFirst();
    }

    public List<BookDto> searchByTitleOrAuthor(String query, int limit) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isEmpty()) {
            return jdbcTemplate.query(
                    "SELECT * FROM books ORDER BY created_at DESC LIMIT ?",
                    BOOK_ROW_MAPPER,
                    limit
            );
        }
        String escapedLower = escapeLikeWildcards(trimmed.toLowerCase());
        String escapedUpper = escapeLikeWildcards(trimmed.toUpperCase());
        String pattern = "%" + escapedLower + "%";
        String isbnPattern = escapedUpper + "%";
        return jdbcTemplate.query(
                """
                SELECT * FROM books
                WHERE LOWER(title) LIKE ? ESCAPE '\\'
                   OR LOWER(author) LIKE ? ESCAPE '\\'
                   OR isbn13 LIKE ? ESCAPE '\\'
                ORDER BY created_at DESC
                LIMIT ?
                """,
                BOOK_ROW_MAPPER,
                pattern, pattern, isbnPattern, limit
        );
    }

    private static String escapeLikeWildcards(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    public record UserYear(UUID userId, int year) {}

    /**
     * Obtiene un lote de libros pendientes de enriquecimiento (PENDING_RETRY / needs_enrichment = TRUE)
     * priorizando los nunca intentados o los intentados hace más tiempo para evitar starvation.
     */
    public List<BookDto> findBooksNeedingEnrichment(int limit) {
        return jdbcTemplate.query(
                """
                SELECT * FROM books
                WHERE needs_enrichment = TRUE
                ORDER BY last_enrichment_attempt_at ASC NULLS FIRST, created_at ASC
                LIMIT ?
                """,
                BOOK_ROW_MAPPER,
                limit
        );
    }

    /**
     * Registra un intento fallido de re-enriquecimiento para desplazar el libro al final de la cola
     * y evitar que libros persistentemente fallidos bloqueen a los demás.
     */
    public void recordEnrichmentRetryAttempt(UUID bookId) {
        jdbcTemplate.update(
                """
                UPDATE books
                SET enrichment_retry_count = enrichment_retry_count + 1,
                    last_enrichment_attempt_at = CURRENT_TIMESTAMP
                WHERE id = ? AND needs_enrichment = TRUE
                """,
                bookId
        );
    }

    /**
     * Devuelve los pares (user_id, year) que poseen lecturas del libro indicado,
     * para invalidar y recalcular sus Wrapped tras completar el enriquecimiento.
     */
    public List<UserYear> findAffectedUserYearsByBookId(UUID bookId) {
        return jdbcTemplate.query(
                """
                SELECT DISTINCT user_id, EXTRACT(YEAR FROM date_read)::INT AS read_year
                FROM user_reads
                WHERE book_id = ?
                """,
                (rs, rowNum) -> new UserYear(rs.getObject("user_id", UUID.class), rs.getInt("read_year")),
                bookId
        );
    }

    /**
     * Upsert atómico con COALESCE para completar solo campos vacíos sin pisar portadas o descripciones existentes.
     * Si el libro estaba en fallback (genres = ['General Fiction'] o ['Fiction']) y llega enriquecimiento real
     * desde OPEN_LIBRARY o COMMUNITY, actualiza los géneros y metadatos enriquecidos.
     */
    public BookDto upsertBook(
            String isbn13,
            String title,
            String author,
            String description,
            Integer pageCount,
            List<String> genres,
            String coverUrl,
            Integer publishYear,
            boolean needsEnrichment,
            String source,
            UUID createdByUserId) {

        UUID newId = UUID.randomUUID();
        String[] genresArr = (genres == null || genres.isEmpty())
                ? new String[]{"Fiction"}
                : genres.toArray(new String[0]);

        return jdbcTemplate.queryForObject(
                """
                INSERT INTO books (
                    id, isbn13, title, author, description, page_count,
                    genres, cover_url, publish_year, needs_enrichment, source, created_by_user_id
                ) VALUES (
                    ?, ?, ?, ?, ?, ?,
                    ?, ?, ?, ?, ?, ?
                )
                ON CONFLICT (isbn13) DO UPDATE SET
                    title = COALESCE(NULLIF(books.title, ''), EXCLUDED.title),
                    author = COALESCE(NULLIF(books.author, ''), EXCLUDED.author),
                    description = COALESCE(books.description, EXCLUDED.description),
                    page_count = CASE
                        WHEN books.source = 'CSV_FALLBACK' AND books.page_count = 250 AND EXCLUDED.page_count IS NOT NULL THEN EXCLUDED.page_count
                        ELSE COALESCE(books.page_count, EXCLUDED.page_count)
                    END,
                    genres = CASE
                        WHEN books.genres IS NULL OR array_length(books.genres, 1) IS NULL THEN EXCLUDED.genres
                        WHEN books.source = 'CSV_FALLBACK' AND EXCLUDED.source IN ('OPEN_LIBRARY', 'COMMUNITY') THEN EXCLUDED.genres
                        ELSE books.genres
                    END,
                    cover_url = COALESCE(books.cover_url, EXCLUDED.cover_url),
                    publish_year = COALESCE(books.publish_year, EXCLUDED.publish_year),
                    needs_enrichment = CASE
                        WHEN books.needs_enrichment = FALSE THEN FALSE
                        ELSE EXCLUDED.needs_enrichment
                    END,
                    last_enrichment_attempt_at = CASE
                        WHEN books.needs_enrichment = TRUE AND EXCLUDED.needs_enrichment = FALSE THEN CURRENT_TIMESTAMP
                        ELSE books.last_enrichment_attempt_at
                    END,
                    source = CASE
                        WHEN books.source = 'COMMUNITY' THEN 'COMMUNITY'
                        WHEN books.source = 'OPEN_LIBRARY' THEN 'OPEN_LIBRARY'
                        ELSE EXCLUDED.source
                    END
                RETURNING *
                """,
                BOOK_ROW_MAPPER,
                newId,
                isbn13,
                title,
                author,
                description,
                pageCount,
                genresArr,
                coverUrl,
                publishYear,
                needsEnrichment,
                source,
                createdByUserId
        );
    }
}

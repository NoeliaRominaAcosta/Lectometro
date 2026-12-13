package com.lectometro.readingwrapped.catalog;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "books")
public class Book {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "isbn13", nullable = false, unique = true, length = 20)
    private String isbn13;

    @Column(name = "title", nullable = false, length = 500)
    private String title;

    @Column(name = "author", nullable = false, length = 500)
    private String author;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;

    @Column(name = "page_count")
    private Integer pageCount;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "genres", columnDefinition = "text[]")
    private List<String> genres;

    @Column(name = "cover_url", length = 1000)
    private String coverUrl;

    @Column(name = "publish_year")
    private Integer publishYear;

    @Column(name = "needs_enrichment", nullable = false)
    private boolean needsEnrichment;

    @Column(name = "source", nullable = false, length = 20)
    private String source;

    @Column(name = "created_by_user_id")
    private UUID createdByUserId;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "enrichment_retry_count", nullable = false)
    private int enrichmentRetryCount;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "last_enrichment_attempt_at")
    private Instant lastEnrichmentAttemptAt;

    protected Book() {}

    public Book(
            UUID id,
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
            UUID createdByUserId,
            Instant createdAt) {
        this.id = id;
        this.isbn13 = isbn13;
        this.title = title;
        this.author = author;
        this.description = description;
        this.pageCount = pageCount;
        this.genres = genres;
        this.coverUrl = coverUrl;
        this.publishYear = publishYear;
        this.needsEnrichment = needsEnrichment;
        this.source = source;
        this.createdByUserId = createdByUserId;
        this.createdAt = createdAt;
        this.enrichmentRetryCount = 0;
        this.lastEnrichmentAttemptAt = null;
    }

    public BookDto toDto() {
        return new BookDto(
                id,
                isbn13,
                title,
                author,
                description,
                pageCount,
                genres != null ? genres : List.of(),
                coverUrl,
                publishYear,
                needsEnrichment,
                source,
                createdByUserId,
                createdAt
        );
    }

    public UUID getId() {
        return id;
    }

    public String getIsbn13() {
        return isbn13;
    }

    public String getTitle() {
        return title;
    }

    public String getAuthor() {
        return author;
    }

    public String getDescription() {
        return description;
    }

    public Integer getPageCount() {
        return pageCount;
    }

    public List<String> getGenres() {
        return genres;
    }

    public String getCoverUrl() {
        return coverUrl;
    }

    public Integer getPublishYear() {
        return publishYear;
    }

    public boolean isNeedsEnrichment() {
        return needsEnrichment;
    }

    public String getSource() {
        return source;
    }

    public UUID getCreatedByUserId() {
        return createdByUserId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public int getEnrichmentRetryCount() {
        return enrichmentRetryCount;
    }

    public Instant getLastEnrichmentAttemptAt() {
        return lastEnrichmentAttemptAt;
    }
}

package com.lectometro.readingwrapped.catalog;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record BookDto(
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
        Instant createdAt
) {}

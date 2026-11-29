package com.lectometro.readingwrapped.ingestion;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ImportJobDto(
        UUID jobId,
        @JsonIgnore UUID userId,
        @JsonIgnore String fileSha256,
        @JsonIgnore String s3Key,
        ImportJobStatus status,
        int totalRows,
        int processedRows,
        int failedRows,
        int progressPercentage,
        List<RowErrorDetail> errors,
        Instant createdAt,
        Instant completedAt
) {
    public record RowErrorDetail(
            int rowNumber,
            String rawIdentifier,
            String reason
    ) {}
}

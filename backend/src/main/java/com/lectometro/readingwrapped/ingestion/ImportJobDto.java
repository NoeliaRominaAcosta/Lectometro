package com.lectometro.readingwrapped.ingestion;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ImportJobDto(
        UUID jobId,
        UUID userId,
        String fileSha256,
        String s3Key,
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

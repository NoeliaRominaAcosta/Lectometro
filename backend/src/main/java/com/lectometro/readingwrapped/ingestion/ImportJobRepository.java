package com.lectometro.readingwrapped.ingestion;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

@Repository
public class ImportJobRepository {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public ImportJobRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    private final RowMapper<ImportJobDto> rowMapper = new RowMapper<>() {
        @Override
        public ImportJobDto mapRow(ResultSet rs, int rowNum) throws SQLException {
            int total = rs.getInt("total_rows");
            int processed = rs.getInt("processed_rows");
            int failed = rs.getInt("failed_rows");
            ImportJobStatus status = ImportJobStatus.valueOf(rs.getString("status"));

            int progressPct = 0;
            if (status == ImportJobStatus.COMPLETED
                    || status == ImportJobStatus.PARTIAL_SUCCESS
                    || status == ImportJobStatus.FAILED) {
                progressPct = 100;
            } else if (total > 0) {
                progressPct = Math.min(99, (int) Math.round(((processed + failed) * 100.0) / total));
            }

            List<ImportJobDto.RowErrorDetail> errors = List.of();
            String errorJson = rs.getString("error_details");
            if (StringUtils.hasText(errorJson)) {
                try {
                    errors = objectMapper.readValue(errorJson, new TypeReference<>() {});
                } catch (Exception ignored) {
                }
            }

            Timestamp createdTs = rs.getTimestamp("created_at");
            Timestamp completedTs = rs.getTimestamp("completed_at");
            String sourceFormat = "AUTO";
            try {
                String sf = rs.getString("source_format");
                if (StringUtils.hasText(sf)) {
                    sourceFormat = sf;
                }
            } catch (SQLException ignored) {
            }

            return new ImportJobDto(
                    rs.getObject("id", UUID.class),
                    rs.getObject("user_id", UUID.class),
                    rs.getString("file_sha256"),
                    rs.getString("s3_key"),
                    sourceFormat,
                    status,
                    total,
                    processed,
                    failed,
                    progressPct,
                    errors,
                    createdTs != null ? createdTs.toInstant() : Instant.now(),
                    completedTs != null ? completedTs.toInstant() : null
            );
        }
    };

    public void createJob(UUID jobId, UUID userId, String fileSha256, String s3Key) {
        createJob(jobId, userId, fileSha256, s3Key, "AUTO");
    }

    public void createJob(UUID jobId, UUID userId, String fileSha256, String s3Key, String sourceFormat) {
        String normalizedFormat = StringUtils.hasText(sourceFormat) ? sourceFormat.trim().toUpperCase() : "AUTO";
        jdbcTemplate.update(
                """
                INSERT INTO import_jobs (id, user_id, file_sha256, s3_key, source_format, status, total_rows, processed_rows, failed_rows, created_at)
                VALUES (?, ?, ?, ?, ?, 'PENDING', 0, 0, 0, CURRENT_TIMESTAMP)
                """,
                jobId, userId, fileSha256, s3Key, normalizedFormat
        );
    }

    public Optional<ImportJobDto> findById(UUID jobId) {
        List<ImportJobDto> list = jdbcTemplate.query(
                "SELECT * FROM import_jobs WHERE id = ?",
                rowMapper,
                jobId
        );
        return list.stream().findFirst();
    }

    /**
     * Guarda optimista en PostgreSQL: valida el estado actual antes de transicionar.
     */
    public boolean transitionStatus(UUID jobId, ImportJobStatus expectedCurrent, ImportJobStatus nextStatus) {
        if (!expectedCurrent.canTransitionTo(nextStatus)) {
            return false;
        }
        int updated = jdbcTemplate.update(
                "UPDATE import_jobs SET status = ? WHERE id = ? AND status = ?",
                nextStatus.name(),
                jobId,
                expectedCurrent.name()
        );
        return updated > 0;
    }

    public void updateProgress(UUID jobId, int totalRows, int processedRows, int failedRows) {
        jdbcTemplate.update(
                """
                UPDATE import_jobs
                SET total_rows = ?, processed_rows = ?, failed_rows = ?
                WHERE id = ?
                """,
                totalRows, processedRows, failedRows, jobId
        );
    }

    public boolean finalizeJob(
            UUID jobId,
            ImportJobStatus expectedCurrent,
            ImportJobStatus finalStatus,
            int totalRows,
            int processedRows,
            int failedRows,
            List<ImportJobDto.RowErrorDetail> errors) {

        if (expectedCurrent == null || !expectedCurrent.canTransitionTo(finalStatus)) {
            return false;
        }

        String errorsJson = "[]";
        try {
            errorsJson = objectMapper.writeValueAsString(errors != null ? errors : List.of());
        } catch (Exception ignored) {
        }

        int updated = jdbcTemplate.update(
                """
                UPDATE import_jobs
                SET status = ?,
                    total_rows = ?,
                    processed_rows = ?,
                    failed_rows = ?,
                    error_details = ?::jsonb,
                    completed_at = CURRENT_TIMESTAMP
                WHERE id = ? AND status = ?
                """,
                finalStatus.name(),
                totalRows,
                processedRows,
                failedRows,
                errorsJson,
                jobId,
                expectedCurrent.name()
        );
        return updated > 0;
    }
}

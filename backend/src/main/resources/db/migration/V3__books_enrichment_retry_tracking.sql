-- =============================================================================
-- V3__books_enrichment_retry_tracking.sql
-- Evita starvation en BookEnrichmentRetryWorker registrando último intento y conteo
-- =============================================================================

ALTER TABLE books
    ADD COLUMN IF NOT EXISTS enrichment_retry_count INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS last_enrichment_attempt_at TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_books_enrichment_retry_queue
    ON books (last_enrichment_attempt_at ASC NULLS FIRST, created_at ASC)
    WHERE needs_enrichment = TRUE;

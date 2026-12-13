-- =============================================================================
-- V4__import_jobs_source_format.sql
-- Persiste el source_format declarado (GOODREADS | STORYGRAPH | AUTO) en import_jobs
-- =============================================================================

ALTER TABLE import_jobs
    ADD COLUMN IF NOT EXISTS source_format VARCHAR(20) NOT NULL DEFAULT 'AUTO';

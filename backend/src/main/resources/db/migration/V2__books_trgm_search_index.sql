-- =============================================================================
-- V2__books_trgm_search_index.sql
-- Habilita búsqueda indexada por subcadena (LIKE '%query%') en título y autor
-- =============================================================================

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE INDEX IF NOT EXISTS idx_books_title_trgm
    ON books USING GIN (LOWER(title) gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_books_author_trgm
    ON books USING GIN (LOWER(author) gin_trgm_ops);

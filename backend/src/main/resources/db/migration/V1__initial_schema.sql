-- =============================================================================
-- V1__initial_schema.sql
-- Esquema relacional consolidado para Reading Wrapped (Lectometro)
-- =============================================================================

-- 1. Control de estado y trazabilidad de cada subida CSV
CREATE TABLE import_jobs (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    file_sha256 VARCHAR(64) NOT NULL,
    s3_key VARCHAR(255) NOT NULL,
    status VARCHAR(30) NOT NULL, -- PENDING | PROCESSING | COMPLETED | PARTIAL_SUCCESS | FAILED
    total_rows INT NOT NULL DEFAULT 0,
    processed_rows INT NOT NULL DEFAULT 0,
    failed_rows INT NOT NULL DEFAULT 0,
    error_details JSONB,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMP
);

CREATE INDEX idx_import_jobs_user_id ON import_jobs (user_id);

-- 2. Catálogo global compartido entre todos los usuarios
CREATE TABLE books (
    id UUID PRIMARY KEY,
    isbn13 VARCHAR(20) NOT NULL UNIQUE, -- ISBN-13 limpio o SYNTH-{14_chars_sha256}
    title VARCHAR(500) NOT NULL,
    author VARCHAR(500) NOT NULL,
    description TEXT,
    page_count INT,
    genres TEXT[],
    cover_url VARCHAR(1000),
    publish_year INT,
    needs_enrichment BOOLEAN NOT NULL DEFAULT FALSE,
    source VARCHAR(20) NOT NULL DEFAULT 'OPEN_LIBRARY', -- 'OPEN_LIBRARY' | 'COMMUNITY' | 'CSV_FALLBACK'
    created_by_user_id UUID,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_books_needs_enrichment ON books (needs_enrichment) WHERE needs_enrichment = TRUE;
CREATE INDEX idx_books_title_author ON books (LOWER(title), LOWER(author));

-- 3. Historial de lectura con Idempotencia Dura
CREATE TABLE user_reads (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    book_id UUID NOT NULL REFERENCES books(id),
    date_read DATE NOT NULL,
    user_rating INT CHECK (user_rating BETWEEN 1 AND 5),
    pages_read INT,
    CONSTRAINT uk_user_book_date UNIQUE (user_id, book_id, date_read)
);

CREATE INDEX idx_user_reads_user_date ON user_reads (user_id, date_read);

-- 4. Vista pre-calculada lista para lectura rápida (CQRS)
CREATE TABLE wrapped_snapshots (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    year INT NOT NULL,
    share_token VARCHAR(64) UNIQUE NOT NULL,
    metrics_payload JSONB NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_user_year UNIQUE (user_id, year)
);

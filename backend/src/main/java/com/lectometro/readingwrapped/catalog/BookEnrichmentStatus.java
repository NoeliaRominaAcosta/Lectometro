package com.lectometro.readingwrapped.catalog;

/**
 * Máquina de Estados de Enriquecimiento de Libros (BACKEND_SPEC.md - Sección 4.1):
 * - ENRICHED: Metadatos obtenidos exitosamente (OpenLibrary o Catálogo Comunitario).
 * - PENDING_RETRY: Fallo temporal de OpenLibrary (503, 429, timeout o Circuit Breaker OPEN).
 * - NOT_APPLICABLE: ISBN sintético (SYNTH-*) o 404 definitivo en OpenLibrary (evita reintentos infinitos).
 */
public enum BookEnrichmentStatus {
    ENRICHED,
    PENDING_RETRY,
    NOT_APPLICABLE;

    public boolean canTransitionTo(BookEnrichmentStatus next) {
        if (next == null) {
            return false;
        }
        return switch (this) {
            case PENDING_RETRY -> next == ENRICHED || next == NOT_APPLICABLE || next == PENDING_RETRY;
            case ENRICHED -> false; // Estado terminal: ya enriquecido
            case NOT_APPLICABLE -> next == ENRICHED; // Solo si la comunidad aporta datos manualmente
        };
    }

    public boolean toNeedsEnrichmentFlag() {
        return this == PENDING_RETRY;
    }

    public static BookEnrichmentStatus fromBookState(String isbn13, boolean needsEnrichment, String source) {
        if (needsEnrichment) {
            return PENDING_RETRY;
        }
        if (IsbnResolver.isSynthetic(isbn13) && "CSV_FALLBACK".equalsIgnoreCase(source)) {
            return NOT_APPLICABLE;
        }
        if ("CSV_FALLBACK".equalsIgnoreCase(source)) {
            return NOT_APPLICABLE;
        }
        return ENRICHED;
    }
}

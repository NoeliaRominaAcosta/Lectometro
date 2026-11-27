package com.lectometro.readingwrapped.ingestion;

public enum ImportJobStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    PARTIAL_SUCCESS,
    FAILED;

    public boolean canTransitionTo(ImportJobStatus next) {
        return switch (this) {
            case PENDING -> next == PROCESSING || next == FAILED;
            case PROCESSING -> next == COMPLETED || next == PARTIAL_SUCCESS || next == FAILED;
            case COMPLETED, PARTIAL_SUCCESS, FAILED -> false;
        };
    }

    public static ImportJobStatus resolveFinalStatus(int processedRows, int failedRows) {
        if (processedRows == 0 && failedRows > 0) {
            return FAILED;
        }
        if (processedRows > 0 && failedRows > 0) {
            return PARTIAL_SUCCESS;
        }
        return COMPLETED;
    }
}

package com.lectometro.readingwrapped.ingestion;

import java.time.LocalDate;

public record ParsedBookRow(
        int rowNumber,
        boolean shouldProcess, // true si Exclusive Shelf / Read Status == 'read'
        String rawIsbn13,
        String rawIsbn10,
        String title,
        String author,
        Integer pageCount,
        Integer publishYear,
        LocalDate dateRead,
        Integer userRating
) {
    public static ParsedBookRow skipped(int rowNumber) {
        return new ParsedBookRow(rowNumber, false, null, null, null, null, null, null, null, null);
    }
}

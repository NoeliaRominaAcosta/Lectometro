package com.lectometro.readingwrapped.ingestion;

public class CsvRowParseException extends RuntimeException {

    private final int rowNumber;
    private final String rawIdentifier;

    public CsvRowParseException(int rowNumber, String rawIdentifier, String message) {
        super(message);
        this.rowNumber = rowNumber;
        this.rawIdentifier = rawIdentifier;
    }

    public int getRowNumber() {
        return rowNumber;
    }

    public String getRawIdentifier() {
        return rawIdentifier;
    }
}

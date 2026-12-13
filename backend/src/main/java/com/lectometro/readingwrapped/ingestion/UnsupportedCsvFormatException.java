package com.lectometro.readingwrapped.ingestion;

public class UnsupportedCsvFormatException extends RuntimeException {
    public UnsupportedCsvFormatException(String message) {
        super(message);
    }
}

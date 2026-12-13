package com.lectometro.readingwrapped.ingestion;

import java.util.Set;
import org.apache.commons.csv.CSVRecord;

public interface CsvFormatParser {

    String formatCode();

    boolean supportsHeaders(Set<String> headers);

    ParsedBookRow parseRecord(int rowNumber, CSVRecord record) throws CsvRowParseException;
}

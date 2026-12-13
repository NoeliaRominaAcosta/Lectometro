package com.lectometro.readingwrapped.ingestion;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class StoryGraphCsvParser implements CsvFormatParser {

    private static final Pattern DATE_TOKEN_PATTERN = Pattern.compile("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})");

    private static final List<DateTimeFormatter> DATE_FORMATTERS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd"),
            DateTimeFormatter.ofPattern("yyyy-M-d"),
            DateTimeFormatter.ofPattern("yyyy/M/d")
    );

    @Override
    public String formatCode() {
        return "STORYGRAPH";
    }

    @Override
    public boolean supportsHeaders(Set<String> headers) {
        return headers.contains("Read Status") || headers.contains("ISBN/UID");
    }

    @Override
    public ParsedBookRow parseRecord(int rowNumber, CSVRecord record) throws CsvRowParseException {
        String status = getSafe(record, "Read Status");
        if (!"read".equalsIgnoreCase(status.trim())) {
            return ParsedBookRow.skipped(rowNumber);
        }

        String rawIsbn = getSafe(record, "ISBN/UID");
        if (!StringUtils.hasText(rawIsbn)) {
            rawIsbn = getSafe(record, "ISBN");
        }
        String rawIdentifier = StringUtils.hasText(rawIsbn) ? rawIsbn.trim() : "ROW-" + rowNumber;

        String rawDate = getSafe(record, "Last Date Read");
        if (!StringUtils.hasText(rawDate)) {
            rawDate = getSafe(record, "Dates Read");
        }
        if (!StringUtils.hasText(rawDate)) {
            return ParsedBookRow.skipped(rowNumber);
        }

        // Extrae la última fecha en formatos simples, rangos ("2026/01/02-2026/01/15", "2026-01-02 - 2026-01-15")
        // o relecturas separadas por coma ("2025/01/01-2025/01/10, 2026/05/01-2026/05/12")
        String datePart = extractLastDateToken(rawDate.trim());

        LocalDate dateRead = datePart != null ? parseDate(datePart) : null;
        if (dateRead == null) {
            throw new CsvRowParseException(
                    rowNumber,
                    rawIdentifier,
                    "Formato de fecha de lectura inválido en StoryGraph: '" + rawDate + "'"
            );
        }

        String title = getSafe(record, "Title");
        String author = getSafe(record, "Authors");
        if (!StringUtils.hasText(author)) {
            author = getSafe(record, "Author");
        }
        if (!StringUtils.hasText(title)) {
            throw new CsvRowParseException(rowNumber, rawIdentifier, "El título del libro está vacío");
        }

        Integer pages = parsePositiveInt(getSafe(record, "Number of Pages"));
        Integer rating = parseRating(getSafe(record, "Star Rating"));

        return new ParsedBookRow(
                rowNumber,
                true,
                rawIsbn,
                null,
                title.trim(),
                StringUtils.hasText(author) ? author.trim() : "Autor Desconocido",
                pages,
                null,
                dateRead,
                rating
        );
    }

    private String extractLastDateToken(String raw) {
        Matcher matcher = DATE_TOKEN_PATTERN.matcher(raw);
        String lastMatch = null;
        while (matcher.find()) {
            lastMatch = matcher.group(1);
        }
        return lastMatch;
    }

    private LocalDate parseDate(String raw) {
        for (DateTimeFormatter fmt : DATE_FORMATTERS) {
            try {
                return LocalDate.parse(raw, fmt);
            } catch (DateTimeParseException ignored) {
            }
        }
        return null;
    }

    private Integer parsePositiveInt(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            int val = (int) Double.parseDouble(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer parseRating(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            int r = (int) Math.round(Double.parseDouble(raw.trim()));
            return (r >= 1 && r <= 5) ? r : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String getSafe(CSVRecord record, String col) {
        return record.isMapped(col) ? record.get(col) : "";
    }
}

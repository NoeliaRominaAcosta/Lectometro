package com.lectometro.readingwrapped.ingestion;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class GoodreadsCsvParser implements CsvFormatParser {

    private static final List<DateTimeFormatter> DATE_FORMATTERS = List.of(
            DateTimeFormatter.ofPattern("yyyy/MM/dd"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            DateTimeFormatter.ofPattern("yyyy/M/d")
    );

    @Override
    public boolean supportsHeaders(Set<String> headers) {
        return headers.contains("Exclusive Shelf") || headers.contains("Book Id");
    }

    @Override
    public ParsedBookRow parseRecord(int rowNumber, CSVRecord record) throws CsvRowParseException {
        String shelf = getSafe(record, "Exclusive Shelf");
        if (StringUtils.hasText(shelf) && !"read".equalsIgnoreCase(shelf.trim())) {
            return ParsedBookRow.skipped(rowNumber);
        }

        String rawIsbn13 = getSafe(record, "ISBN13");
        String rawIsbn10 = getSafe(record, "ISBN");
        String rawIdentifier = cleanDisplayIdentifier(rawIsbn13, rawIsbn10, getSafe(record, "Book Id"));

        String rawDateRead = getSafe(record, "Date Read");
        String rawDateAdded = getSafe(record, "Date Added");
        String dateCandidate = StringUtils.hasText(rawDateRead) ? rawDateRead.trim() : rawDateAdded.trim();

        if (!StringUtils.hasText(dateCandidate)) {
            return ParsedBookRow.skipped(rowNumber);
        }

        LocalDate dateRead = parseDate(dateCandidate);
        if (dateRead == null) {
            throw new CsvRowParseException(
                    rowNumber,
                    rawIdentifier,
                    "Formato de fecha de lectura inválido: '" + dateCandidate + "'"
            );
        }

        String title = getSafe(record, "Title");
        String author = getSafe(record, "Author");
        if (!StringUtils.hasText(title)) {
            throw new CsvRowParseException(rowNumber, rawIdentifier, "El título del libro está vacío");
        }

        Integer pages = parsePositiveInt(getSafe(record, "Number of Pages"));
        Integer pubYear = parsePositiveInt(getSafe(record, "Original Publication Year"));
        if (pubYear == null) {
            pubYear = parsePositiveInt(getSafe(record, "Year Published"));
        }
        Integer rating = parsePositiveInt(getSafe(record, "My Rating"));
        if (rating != null && (rating < 1 || rating > 5)) {
            rating = null;
        }

        return new ParsedBookRow(
                rowNumber,
                true,
                rawIsbn13,
                rawIsbn10,
                title.trim(),
                StringUtils.hasText(author) ? author.trim() : "Autor Desconocido",
                pages,
                pubYear,
                dateRead,
                rating
        );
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

    private String cleanDisplayIdentifier(String raw13, String raw10, String bookId) {
        String candidate = StringUtils.hasText(raw13) ? raw13 : (StringUtils.hasText(raw10) ? raw10 : bookId);
        if (!StringUtils.hasText(candidate)) {
            return "UNKNOWN";
        }
        return candidate.replace("=", "").replace("\"", "").trim();
    }

    private String getSafe(CSVRecord record, String col) {
        return record.isMapped(col) ? record.get(col) : "";
    }
}

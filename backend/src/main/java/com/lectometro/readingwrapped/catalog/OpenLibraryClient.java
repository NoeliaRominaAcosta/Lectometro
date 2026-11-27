package com.lectometro.readingwrapped.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import io.github.resilience4j.retry.annotation.Retry;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

@Component
public class OpenLibraryClient {

    private static final Logger log = LoggerFactory.getLogger(OpenLibraryClient.class);
    private static final Pattern YEAR_PATTERN = Pattern.compile("(\\d{4})");

    private final RestClient restClient;

    public OpenLibraryClient(
            RestClient.Builder restClientBuilder,
            @Value("${app.openlibrary.base-url:http://localhost:8089}") String baseUrl) {
        this.restClient = restClientBuilder.baseUrl(baseUrl).build();
    }

    public record ExternalBookMetadata(
            String title,
            String description,
            Integer pageCount,
            List<String> genres,
            String coverUrl,
            Integer publishYear,
            boolean needsEnrichment,
            String source
    ) {}

    @RateLimiter(name = "openLibraryApi")
    @CircuitBreaker(name = "openLibraryApi", fallbackMethod = "fallbackBookMetadata")
    @Retry(name = "openLibraryApi")
    public ExternalBookMetadata fetchByIsbn(
            String isbn13,
            String fallbackTitle,
            String fallbackAuthor,
            Integer fallbackPages,
            Integer fallbackPublishYear) {

        JsonNode root = restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/books")
                        .queryParam("bibkeys", "ISBN:" + isbn13)
                        .queryParam("format", "json")
                        .queryParam("jscmd", "data")
                        .build())
                .retrieve()
                .body(JsonNode.class);

        if (root == null || root.isEmpty()) {
            return new ExternalBookMetadata(
                    fallbackTitle,
                    null,
                    fallbackPages,
                    List.of("Fiction"),
                    "https://covers.openlibrary.org/b/isbn/" + isbn13 + "-L.jpg",
                    fallbackPublishYear,
                    false,
                    "OPEN_LIBRARY"
            );
        }

        JsonNode bookNode = root.path("ISBN:" + isbn13);
        if (bookNode.isMissingNode() && root.elements().hasNext()) {
            bookNode = root.elements().next();
        }

        String title = StringUtils.hasText(fallbackTitle)
                ? fallbackTitle
                : bookNode.path("title").asText("Libro " + isbn13);

        Integer pages = fallbackPages != null && fallbackPages > 0
                ? fallbackPages
                : (bookNode.hasNonNull("number_of_pages") ? bookNode.get("number_of_pages").asInt() : 250);

        Integer pubYear = fallbackPublishYear;
        if (bookNode.hasNonNull("publish_date")) {
            Matcher m = YEAR_PATTERN.matcher(bookNode.get("publish_date").asText(""));
            if (m.find()) {
                pubYear = Integer.parseInt(m.group(1));
            }
        }

        List<String> genres = new ArrayList<>();
        JsonNode subjectsNode = bookNode.path("subjects");
        if (subjectsNode.isArray()) {
            for (JsonNode sub : subjectsNode) {
                String name = sub.isObject() ? sub.path("name").asText("") : sub.asText("");
                if (StringUtils.hasText(name) && genres.size() < 5) {
                    genres.add(name);
                }
            }
        }
        if (genres.isEmpty()) {
            genres.add("Fiction");
        }

        String coverUrl = bookNode.path("cover").path("large").asText(
                "https://covers.openlibrary.org/b/isbn/" + isbn13 + "-L.jpg");

        return new ExternalBookMetadata(
                title,
                null,
                pages,
                genres,
                coverUrl,
                pubYear,
                false,
                "OPEN_LIBRARY"
        );
    }

    @SuppressWarnings("unused")
    public ExternalBookMetadata fallbackBookMetadata(
            String isbn13,
            String fallbackTitle,
            String fallbackAuthor,
            Integer fallbackPages,
            Integer fallbackPublishYear,
            Throwable ex) {

        if (ex instanceof CallNotPermittedException) {
            log.debug("CircuitBreaker OPEN para OpenLibrary (ISBN {}). Aplicando fallback instantáneo.", isbn13);
        } else {
            log.warn("Fallo al consultar OpenLibrary para ISBN {}: {}. Aplicando CSV_FALLBACK.",
                    isbn13, ex.getMessage());
        }

        return new ExternalBookMetadata(
                StringUtils.hasText(fallbackTitle) ? fallbackTitle : "Libro " + isbn13,
                null,
                fallbackPages != null ? fallbackPages : 250,
                List.of("General Fiction"),
                null,
                fallbackPublishYear,
                true,
                "CSV_FALLBACK"
        );
    }
}

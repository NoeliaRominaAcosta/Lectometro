package com.lectometro.readingwrapped;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lectometro.readingwrapped.analytics.AnalyticsService;
import com.lectometro.readingwrapped.analytics.WrappedPayload;
import com.lectometro.readingwrapped.catalog.Book;
import com.lectometro.readingwrapped.catalog.BookEnrichmentStatus;
import com.lectometro.readingwrapped.catalog.IsbnResolver;
import com.lectometro.readingwrapped.ingestion.CsvRowParseException;
import com.lectometro.readingwrapped.ingestion.GoodreadsCsvParser;
import com.lectometro.readingwrapped.ingestion.ImportJobDto;
import com.lectometro.readingwrapped.ingestion.ImportJobStatus;
import com.lectometro.readingwrapped.ingestion.ParsedBookRow;
import com.lectometro.readingwrapped.ingestion.StoryGraphCsvParser;
import com.lectometro.readingwrapped.shared.UserContextResolver;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CoreDomainTests {

    @Test
    void testIsbnCleaningAndSyntheticDeterminism() {
        // 1. Limpieza de formato Goodreads ="9780441172719"
        String cleaned = IsbnResolver.resolveIsbn13OrSynthetic("=\"9780441172719\"", "", "Dune", "Frank Herbert");
        assertEquals("9780441172719", cleaned);

        // 2. Conversión de ISBN-10 a ISBN-13
        String converted = IsbnResolver.resolveIsbn13OrSynthetic("", "0441172717", "Dune", "Frank Herbert");
        assertEquals("9780441172719", converted);

        // 3. ISBN Sintético determinístico cuando no hay ISBN
        String synth1 = IsbnResolver.resolveIsbn13OrSynthetic("=\"\"", "=\"\"", "Nuestra parte de noche", "Mariana Enríquez");
        String synth2 = IsbnResolver.resolveIsbn13OrSynthetic(null, null, "  nuestra PARTE de noche ", "MARIANA ENRIQUEZ");
        assertTrue(synth1.startsWith("SYNTH-"));
        assertEquals(20, synth1.length());
        assertEquals(synth1, synth2, "El ISBN sintético debe ser idéntico al normalizar acentos, espacios y mayúsculas");
    }

    @Test
    void testImportJobStateMachineTransitions() {
        assertTrue(ImportJobStatus.PENDING.canTransitionTo(ImportJobStatus.PROCESSING));
        assertTrue(ImportJobStatus.PROCESSING.canTransitionTo(ImportJobStatus.COMPLETED));
        assertTrue(ImportJobStatus.PROCESSING.canTransitionTo(ImportJobStatus.PARTIAL_SUCCESS));
        assertTrue(ImportJobStatus.PROCESSING.canTransitionTo(ImportJobStatus.FAILED));
        assertFalse(ImportJobStatus.COMPLETED.canTransitionTo(ImportJobStatus.PROCESSING));

        assertEquals(ImportJobStatus.COMPLETED, ImportJobStatus.resolveFinalStatus(100, 0));
        assertEquals(ImportJobStatus.PARTIAL_SUCCESS, ImportJobStatus.resolveFinalStatus(98, 2));
        assertEquals(ImportJobStatus.FAILED, ImportJobStatus.resolveFinalStatus(0, 5));
    }

    @Test
    void testGoodreadsAndStoryGraphCsvStrategies() throws Exception {
        GoodreadsCsvParser goodreadsParser = new GoodreadsCsvParser();
        String goodreadsCsv = """
                Book Id,Title,Author,ISBN,ISBN13,My Rating,Number of Pages,Original Publication Year,Date Read,Date Added,Exclusive Shelf
                101,Dune,Frank Herbert,="0441172717",="9780441172719",5,688,1965,2026/07/15,2026/01/01,read
                102,Pendiente,Autor X,="",="",0,300,2020,,,to-read
                103,Corrupto,Autor Y,="",="ISBN-BAD",3,200,2020,2026/99/99,2026/01/01,read
                """;

        try (CSVParser parser = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build()
                .parse(new StringReader(goodreadsCsv))) {
            var records = parser.getRecords();
            assertTrue(goodreadsParser.supportsHeaders(parser.getHeaderMap().keySet()));

            ParsedBookRow row1 = goodreadsParser.parseRecord(1, records.get(0));
            assertTrue(row1.shouldProcess());
            assertEquals("Dune", row1.title());
            assertEquals(LocalDate.of(2026, 7, 15), row1.dateRead());
            assertEquals(5, row1.userRating());
            assertEquals(688, row1.pageCount());

            ParsedBookRow row2 = goodreadsParser.parseRecord(2, records.get(1));
            assertFalse(row2.shouldProcess(), "Un libro en 'to-read' debe ser omitido");

            assertThrows(CsvRowParseException.class, () -> goodreadsParser.parseRecord(3, records.get(2)));
        }

        StoryGraphCsvParser storyGraphParser = new StoryGraphCsvParser();
        String storyGraphCsv = """
                Title,Authors,ISBN/UID,Number of Pages,Read Status,Last Date Read,Star Rating
                El camino de los reyes,Brandon Sanderson,9788466657662,1200,read,2026-08-20,4.5
                """;
        try (CSVParser parser = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build()
                .parse(new StringReader(storyGraphCsv))) {
            CSVRecord rec = parser.getRecords().getFirst();
            assertTrue(storyGraphParser.supportsHeaders(parser.getHeaderMap().keySet()));
            ParsedBookRow parsed = storyGraphParser.parseRecord(1, rec);
            assertTrue(parsed.shouldProcess());
            assertEquals("El camino de los reyes", parsed.title());
            assertEquals(1200, parsed.pageCount());
            assertEquals(LocalDate.of(2026, 8, 20), parsed.dateRead());
            assertEquals(5, parsed.userRating());
        }
    }

    @Test
    void testDeterministicArchetypePriorityRules() throws Exception {
        AnalyticsService service = new AnalyticsService(null, null, new ObjectMapper());
        Method evalMethod = AnalyticsService.class.getDeclaredMethod(
                "evaluateArchetype", int.class, int.class, double.class, List.class, List.class);
        evalMethod.setAccessible(true);

        // 1. TOME_DEVOURER (totalBooks >= 10 && avgPages >= 500)
        WrappedPayload.ArchetypeMetrics a1 = (WrappedPayload.ArchetypeMetrics) evalMethod.invoke(
                service, 12, 7200, 4.5, List.of(), List.of());
        assertEquals("TOME_DEVOURER", a1.code());

        // 2. SPRINTER_READER (totalBooks >= 50 && avgPages < 280)
        WrappedPayload.ArchetypeMetrics a2 = (WrappedPayload.ArchetypeMetrics) evalMethod.invoke(
                service, 55, 11000, 4.0, List.of(), List.of());
        assertEquals("SPRINTER_READER", a2.code());

        // 3. GENRE_SPECIALIST (topGenre.percentage >= 60.0)
        WrappedPayload.ArchetypeMetrics a3 = (WrappedPayload.ArchetypeMetrics) evalMethod.invoke(
                service,
                20,
                6000,
                4.2,
                List.of(new WrappedPayload.GenreStat("Science Fiction", 14, 70.0)),
                List.of());
        assertEquals("GENRE_SPECIALIST", a3.code());
        assertTrue(a3.title().contains("Science Fiction"));

        // 4. AUTHOR_LOYALIST (topAuthor.booksRead >= 5)
        WrappedPayload.ArchetypeMetrics a4 = (WrappedPayload.ArchetypeMetrics) evalMethod.invoke(
                service,
                15,
                4500,
                4.1,
                List.of(new WrappedPayload.GenreStat("Fantasy", 5, 33.3)),
                List.of(new WrappedPayload.AuthorStat("Isaac Asimov", 6, 1800)));
        assertEquals("AUTHOR_LOYALIST", a4.code());
        assertTrue(a4.title().contains("Isaac Asimov"));

        // 5. HARSH_CRITIC (averageRatingGiven <= 2.8)
        WrappedPayload.ArchetypeMetrics a5 = (WrappedPayload.ArchetypeMetrics) evalMethod.invoke(
                service, 10, 3000, 2.4, List.of(), List.of());
        assertEquals("HARSH_CRITIC", a5.code());

        // 6. ECLECTIC_EXPLORER (Default)
        WrappedPayload.ArchetypeMetrics a6 = (WrappedPayload.ArchetypeMetrics) evalMethod.invoke(
                service, 10, 3000, 4.0, List.of(), List.of());
        assertEquals("ECLECTIC_EXPLORER", a6.code());
    }

    @Test
    void testGoodreadsRequiresDateReadAndDoesNotFallbackToDateAdded() throws Exception {
        GoodreadsCsvParser goodreadsParser = new GoodreadsCsvParser();
        String goodreadsCsv = """
                Book Id,Title,Author,ISBN,ISBN13,My Rating,Number of Pages,Original Publication Year,Date Read,Date Added,Exclusive Shelf
                104,Libro Sin Date Read,Autor Z,="",="9780441172719",4,320,2021,,2026/03/10,read
                """;
        try (CSVParser parser = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build()
                .parse(new StringReader(goodreadsCsv))) {
            CSVRecord record = parser.getRecords().getFirst();
            ParsedBookRow row = goodreadsParser.parseRecord(1, record);
            assertFalse(row.shouldProcess(), "Si Date Read está vacío no debe procesarse usando Date Added");
        }
    }

    @Test
    void testSignedJwtAndGuestSessionResolutionAndImportJobDtoContract() throws Exception {
        String secret = "test-hmac-secret-key-2026";
        UUID expectedUser = UUID.randomUUID();

        // 1. JWT firmado válido
        String jwt = UserContextResolver.createSignedJwt(expectedUser, 300, secret);
        UUID resolvedFromJwt = UserContextResolver.resolveUserId(null, "Bearer " + jwt, secret);
        assertEquals(expectedUser, resolvedFromJwt);

        // 2. JWT adulterado debe fallar
        assertThrows(IllegalArgumentException.class,
                () -> UserContextResolver.resolveUserId(null, "Bearer " + jwt + "tampered", secret));

        // 3. Guest UUID firmado válido
        String signedGuest = UserContextResolver.createSignedGuestSession(expectedUser, secret);
        UUID resolvedFromGuest = UserContextResolver.resolveUserId(signedGuest, null, secret);
        assertEquals(expectedUser, resolvedFromGuest);

        // 4. Contrato JSON de ImportJobDto (Sección 3.2: no debe exponer userId, fileSha256 ni s3Key)
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        ImportJobDto dto = new ImportJobDto(
                UUID.randomUUID(),
                expectedUser,
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                "uploads/u/j.csv",
                ImportJobStatus.PARTIAL_SUCCESS,
                10,
                9,
                1,
                100,
                List.of(new ImportJobDto.RowErrorDetail(4, "ISBN-X", "Fecha inválida")),
                Instant.now(),
                Instant.now()
        );
        JsonNode jsonNode = mapper.readTree(mapper.writeValueAsString(dto));
        assertTrue(jsonNode.has("jobId"));
        assertTrue(jsonNode.has("status"));
        assertFalse(jsonNode.has("userId"));
        assertFalse(jsonNode.has("fileSha256"));
        assertFalse(jsonNode.has("s3Key"));

        // 5. Entidad Book -> BookDto
        Book entity = new Book(
                UUID.randomUUID(),
                "9789878433127",
                "Nuestra parte de noche",
                "Mariana Enriquez",
                "Descripción",
                672,
                List.of("Horror"),
                "https://cdn/covers/b1.webp",
                2019,
                false,
                "COMMUNITY",
                expectedUser,
                Instant.now()
        );
        assertEquals("9789878433127", entity.toDto().isbn13());
    }

    @Test
    void testBookEnrichmentStatusStateMachine() {
        // 1. Transiciones válidas desde PENDING_RETRY
        assertTrue(BookEnrichmentStatus.PENDING_RETRY.canTransitionTo(BookEnrichmentStatus.ENRICHED));
        assertTrue(BookEnrichmentStatus.PENDING_RETRY.canTransitionTo(BookEnrichmentStatus.NOT_APPLICABLE));

        // 2. ENRICHED es estado terminal (no vuelve a PENDING_RETRY ni NOT_APPLICABLE)
        assertFalse(BookEnrichmentStatus.ENRICHED.canTransitionTo(BookEnrichmentStatus.PENDING_RETRY));
        assertFalse(BookEnrichmentStatus.ENRICHED.canTransitionTo(BookEnrichmentStatus.NOT_APPLICABLE));

        // 3. NOT_APPLICABLE no permite pasar a PENDING_RETRY (evita reintentos infinitos en SYNTH-* o 404)
        assertFalse(BookEnrichmentStatus.NOT_APPLICABLE.canTransitionTo(BookEnrichmentStatus.PENDING_RETRY));
        assertTrue(BookEnrichmentStatus.NOT_APPLICABLE.canTransitionTo(BookEnrichmentStatus.ENRICHED));

        // 4. Flag needs_enrichment solo es true para PENDING_RETRY
        assertTrue(BookEnrichmentStatus.PENDING_RETRY.toNeedsEnrichmentFlag());
        assertFalse(BookEnrichmentStatus.ENRICHED.toNeedsEnrichmentFlag());
        assertFalse(BookEnrichmentStatus.NOT_APPLICABLE.toNeedsEnrichmentFlag());

        // 5. Resolución desde estado persistido
        assertEquals(
                BookEnrichmentStatus.NOT_APPLICABLE,
                BookEnrichmentStatus.fromBookState("SYNTH-1234567890abcd", false, "CSV_FALLBACK"));
        assertEquals(
                BookEnrichmentStatus.PENDING_RETRY,
                BookEnrichmentStatus.fromBookState("9780441172719", true, "CSV_FALLBACK"));
        assertEquals(
                BookEnrichmentStatus.ENRICHED,
                BookEnrichmentStatus.fromBookState("9780441172719", false, "OPEN_LIBRARY"));
    }
}

package com.lectometro.readingwrapped;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lectometro.readingwrapped.analytics.AnalyticsService;
import com.lectometro.readingwrapped.analytics.WrappedPayload;
import com.lectometro.readingwrapped.catalog.Book;
import com.lectometro.readingwrapped.catalog.BookDto;
import com.lectometro.readingwrapped.catalog.BookEnrichmentStatus;
import com.lectometro.readingwrapped.catalog.BookJdbcRepository;
import com.lectometro.readingwrapped.catalog.CatalogService;
import com.lectometro.readingwrapped.catalog.IsbnResolver;
import com.lectometro.readingwrapped.catalog.OpenLibraryClient;
import com.lectometro.readingwrapped.ingestion.CsvRowParseException;
import com.lectometro.readingwrapped.ingestion.GoodreadsCsvParser;
import com.lectometro.readingwrapped.ingestion.ImportJobDto;
import com.lectometro.readingwrapped.ingestion.ImportJobRepository;
import com.lectometro.readingwrapped.ingestion.ImportJobStatus;
import com.lectometro.readingwrapped.ingestion.ImportWorkerListener;
import com.lectometro.readingwrapped.ingestion.IngestionService;
import com.lectometro.readingwrapped.ingestion.ParsedBookRow;
import com.lectometro.readingwrapped.ingestion.StoryGraphCsvParser;
import com.lectometro.readingwrapped.ingestion.UnsupportedCsvFormatException;
import com.lectometro.readingwrapped.shared.AuthController;
import com.lectometro.readingwrapped.shared.ResourceNotFoundException;
import com.lectometro.readingwrapped.shared.UnauthorizedException;
import com.lectometro.readingwrapped.shared.UserContextResolver;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

        // 2. JWT adulterado o expirado debe fallar con UnauthorizedException (401)
        assertThrows(UnauthorizedException.class,
                () -> UserContextResolver.resolveUserId(null, "Bearer " + jwt + "tampered", secret));
        String expiredJwt = UserContextResolver.createSignedJwt(expectedUser, -10, secret);
        assertThrows(UnauthorizedException.class,
                () -> UserContextResolver.resolveUserId(null, "Bearer " + expiredJwt, secret));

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

    @Test
    void testBookEnrichmentRetryJobAndWorker() {
        List<BookDto> upsertedBooks = new java.util.ArrayList<>();
        BookJdbcRepository bookRepository = new BookJdbcRepository(null) {
            @Override
            public List<BookDto> findBooksNeedingEnrichment(int limit) {
                return List.of(
                        // Libro 1: En PENDING_RETRY -> OpenLibrary ahora responde OK (transiciona a ENRICHED)
                        new BookDto(
                                UUID.randomUUID(), "9780441172719", "Dune", "Frank Herbert", null, 250,
                                List.of("General Fiction"), null, 1965, true, "CSV_FALLBACK", null, Instant.now()),
                        // Libro 2: En PENDING_RETRY -> OpenLibrary sigue caído (503 -> permanece en PENDING_RETRY)
                        new BookDto(
                                UUID.randomUUID(), "9788466657662", "El camino de los reyes", "Brandon Sanderson", null, 1200,
                                List.of("General Fiction"), null, 2010, true, "CSV_FALLBACK", null, Instant.now()),
                        // Libro 3: En PENDING_RETRY -> OpenLibrary devuelve 404 / {} (transiciona a NOT_APPLICABLE)
                        new BookDto(
                                UUID.randomUUID(), "9789999999999", "Edición Rara", "Autor Indie", null, 200,
                                List.of("General Fiction"), null, 2022, true, "CSV_FALLBACK", null, Instant.now())
                );
            }

            @Override
            public BookDto upsertBook(
                    String isbn13,
                    String title,
                    String author,
                    String description,
                    Integer pageCount,
                    List<String> genres,
                    String coverUrl,
                    Integer publishYear,
                    boolean needsEnrichment,
                    String source,
                    UUID createdByUserId) {
                BookDto saved = new BookDto(
                        UUID.randomUUID(), isbn13, title, author, description, pageCount,
                        genres, coverUrl, publishYear, needsEnrichment, source, createdByUserId, Instant.now());
                upsertedBooks.add(saved);
                return saved;
            }
        };

        OpenLibraryClient openLibraryClient = new OpenLibraryClient((org.springframework.web.client.RestClient) null) {
            @Override
            public ExternalBookMetadata fetchByIsbn(
                    String isbn13,
                    String fallbackTitle,
                    String fallbackAuthor,
                    Integer fallbackPages,
                    Integer fallbackPublishYear) {
                return switch (isbn13) {
                    case "9780441172719" -> new ExternalBookMetadata(
                            "Dune", null, 688, List.of("Science Fiction"),
                            "https://covers.openlibrary.org/b/isbn/9780441172719-L.jpg", 1965,
                            BookEnrichmentStatus.ENRICHED, false, "OPEN_LIBRARY"
                    );
                    case "9788466657662" -> new ExternalBookMetadata(
                            "El camino de los reyes", null, 1200, List.of("General Fiction"),
                            null, 2010,
                            BookEnrichmentStatus.PENDING_RETRY, true, "CSV_FALLBACK"
                    );
                    default -> new ExternalBookMetadata(
                            "Edición Rara", null, 200, List.of("Fiction"),
                            null, 2022,
                            BookEnrichmentStatus.NOT_APPLICABLE, false, "CSV_FALLBACK"
                    );
                };
            }
        };

        StringRedisTemplate redisTemplate = new StringRedisTemplate();
        CatalogService catalogService = new CatalogService(
                bookRepository,
                openLibraryClient,
                redisTemplate,
                new ObjectMapper().findAndRegisterModules(),
                null,
                null,
                null
        );

        int resolved = catalogService.retryPendingBookEnrichments(25);
        assertEquals(2, resolved, "Solo los libros que pasan a ENRICHED o NOT_APPLICABLE deben contarse como resueltos");
        assertEquals(2, upsertedBooks.size(), "El libro que sigue en PENDING_RETRY no debe generar escritura innecesaria");

        BookDto resolvedDune = upsertedBooks.get(0);
        assertEquals("9780441172719", resolvedDune.isbn13());
        assertFalse(resolvedDune.needsEnrichment());
        assertEquals("OPEN_LIBRARY", resolvedDune.source());
        assertEquals(688, resolvedDune.pageCount());
        assertEquals(List.of("Science Fiction"), resolvedDune.genres());

        BookDto resolvedRare = upsertedBooks.get(1);
        assertEquals("9789999999999", resolvedRare.isbn13());
        assertFalse(resolvedRare.needsEnrichment());
        assertEquals("CSV_FALLBACK", resolvedRare.source());
    }

    @Test
    void testOpenLibraryDescriptionExtraction() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        // 1. Campo "description" como objeto {"type": "/type/text", "value": "..."}
        JsonNode nodeWithDescObj = mapper.readTree("""
                {
                  "title": "Dune",
                  "description": { "type": "/type/text", "value": "A mythic and emotionally charged hero's journey." }
                }
                """);
        assertEquals(
                "A mythic and emotionally charged hero's journey.",
                OpenLibraryClient.extractDescription(nodeWithDescObj));

        // 2. Campo "notes" como String directo en /api/books?jscmd=data
        JsonNode nodeWithNotes = mapper.readTree("""
                {
                  "title": "El camino de los reyes",
                  "notes": " Primera entrega del Archivo de las Tormentas. "
                }
                """);
        assertEquals(
                "Primera entrega del Archivo de las Tormentas.",
                OpenLibraryClient.extractDescription(nodeWithNotes));

        // 3. Campo "excerpts" como arreglo [{"text": "..."}]
        JsonNode nodeWithExcerpts = mapper.readTree("""
                {
                  "title": "La metamorfosis",
                  "excerpts": [
                    { "text": "Cuando Gregorio Samsa se despertó una mañana después de un sueño intranquilo..." }
                  ]
                }
                """);
        assertEquals(
                "Cuando Gregorio Samsa se despertó una mañana después de un sueño intranquilo...",
                OpenLibraryClient.extractDescription(nodeWithExcerpts));

        // 4. Sin descripción, notas ni extractos -> null
        JsonNode nodeEmpty = mapper.readTree("""
                {
                  "title": "Libro sin sinopsis"
                }
                """);
        assertNull(OpenLibraryClient.extractDescription(nodeEmpty));
    }

    @Test
    void testGuestSessionEndpointIssuanceAndVerification() {
        new UserContextResolver("test-hmac-secret-key-2026");
        AuthController authController = new AuthController(3600L);

        // 1. Sin headers previos -> genera nuevo UUID aleatorio y emite sesión firmada + JWT
        AuthController.GuestSessionResponse session1 = authController.createGuestSession(null, null);
        assertNotNull(session1.userId());
        assertNotEquals(UserContextResolver.DEFAULT_ANONYMOUS_USER, session1.userId());
        assertEquals(3600L, session1.expiresInSeconds());

        // Verificar que tanto el token Bearer como el signedGuestId resuelven al mismo userId
        assertEquals(session1.userId(), UserContextResolver.resolveUserId(null, "Bearer " + session1.token()));
        assertEquals(session1.userId(), UserContextResolver.resolveUserId(session1.signedGuestId(), null));

        // 2. Si el cliente ya tenía un UUID o sesión firmada válida, conserva el mismo userId al renovar
        AuthController.GuestSessionResponse renewed = authController.createGuestSession(session1.signedGuestId(), null);
        assertEquals(session1.userId(), renewed.userId());
    }

    @Test
    void testCsvParsersSkipBlankShelfAndSupportStoryGraphIsoRanges() throws Exception {
        GoodreadsCsvParser goodreadsParser = new GoodreadsCsvParser();
        String grCsv = """
                Book Id,Title,Author,ISBN,ISBN13,My Rating,Number of Pages,Original Publication Year,Date Read,Date Added,Exclusive Shelf
                201,Sin Estanteria,Autor A,="",="9780441172719",4,300,2020,2026/04/10,2026/04/01,
                """;
        try (CSVParser parser = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build()
                .parse(new StringReader(grCsv))) {
            ParsedBookRow row = goodreadsParser.parseRecord(1, parser.getRecords().getFirst());
            assertFalse(row.shouldProcess(), "Fila sin Exclusive Shelf='read' debe ser omitida");
        }

        StoryGraphCsvParser storyGraphParser = new StoryGraphCsvParser();
        String sgCsv = """
                Title,Authors,ISBN/UID,Number of Pages,Read Status,Last Date Read,Dates Read,Star Rating
                Libro Rango ISO,Autor B,9780441172719,400,read,,2026-01-02 - 2026-01-15,4.0
                Libro Relectura,Autor C,9788466657662,500,read,,"2025/01/01-2025/01/10, 2026/05/01-2026/05/12",5.0
                Libro Sin Estado,Autor D,9788420651361,100,,,2026-02-01,3.0
                Libro Fecha Mala,Autor E,9788420651362,100,read,,2026-01-02 - 2026/99/99,3.0
                """;
        try (CSVParser parser = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build()
                .parse(new StringReader(sgCsv))) {
            var records = parser.getRecords();
            ParsedBookRow isoRange = storyGraphParser.parseRecord(1, records.get(0));
            assertTrue(isoRange.shouldProcess());
            assertEquals(LocalDate.of(2026, 1, 15), isoRange.dateRead());

            ParsedBookRow reread = storyGraphParser.parseRecord(2, records.get(1));
            assertTrue(reread.shouldProcess());
            assertEquals(LocalDate.of(2026, 5, 12), reread.dateRead());

            ParsedBookRow blankStatus = storyGraphParser.parseRecord(3, records.get(2));
            assertFalse(blankStatus.shouldProcess(), "Fila sin Read Status='read' debe ser omitida");

            assertThrows(CsvRowParseException.class, () -> storyGraphParser.parseRecord(4, records.get(3)));
        }
    }

    @Test
    void testWorkerRejectsUnsupportedCsvHeaders() {
        ImportWorkerListener listener = new ImportWorkerListener(
                new ObjectMapper(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(new GoodreadsCsvParser(), new StoryGraphCsvParser())
        );

        assertThrows(
                UnsupportedCsvFormatException.class,
                () -> listener.selectParserStrategy(Set.of("col_a", "col_b", "col_c"))
        );
    }

    @Test
    void testJobStatusEnforcesUserOwnership() {
        UUID ownerId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        ImportJobDto storedJob = new ImportJobDto(
                jobId, ownerId, "a".repeat(64), "uploads/" + ownerId + "/" + jobId + ".csv",
                ImportJobStatus.PROCESSING, 100, 50, 0, 50, List.of(), Instant.now(), null);

        ImportJobRepository repo = new ImportJobRepository(null, new ObjectMapper()) {
            @Override
            public Optional<ImportJobDto> findById(UUID id) {
                return jobId.equals(id) ? Optional.of(storedJob) : Optional.empty();
            }
        };

        IngestionService service = new IngestionService(repo, null, null);
        assertEquals(jobId, service.getJobStatus(jobId, ownerId).jobId());
        assertThrows(ResourceNotFoundException.class, () -> service.getJobStatus(jobId, otherUserId));
    }

    @Test
    void testCreateCommunityBookDefersWrappedRecalculationUntilAfterCommit() {
        UUID userId = UUID.randomUUID();
        AtomicBoolean invalidated = new AtomicBoolean(false);
        AtomicBoolean recalculated = new AtomicBoolean(false);

        BookJdbcRepository bookRepo = new BookJdbcRepository(null) {
            @Override
            public BookDto upsertBook(
                    String isbn13, String title, String author, String description, Integer pageCount,
                    List<String> genres, String coverUrl, Integer publishYear,
                    boolean needsEnrichment, String source, UUID createdByUserId) {
                return new BookDto(
                        UUID.randomUUID(), isbn13, title, author, description, pageCount,
                        genres, coverUrl, publishYear, needsEnrichment, source, createdByUserId, Instant.now());
            }
        };

        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate() {
            @Override
            public int update(String sql, Object... args) {
                return 1;
            }
        };

        AnalyticsService analyticsService = new AnalyticsService(null, null, new ObjectMapper()) {
            @Override
            public void invalidateUserWrappedCache(UUID uid, int year) {
                invalidated.set(true);
            }

            @Override
            public void recalculateAndCacheWrappedAsync(UUID uid, int year) {
                recalculated.set(true);
            }
        };

        CatalogService catalogService = new CatalogService(
                bookRepo, null, new StringRedisTemplate(), new ObjectMapper().findAndRegisterModules(),
                null, jdbc, analyticsService);

        TransactionSynchronizationManager.initSynchronization();
        try {
            var req = new com.lectometro.readingwrapped.catalog.CatalogController.CreateCommunityBookRequest(
                    "9789878433127",
                    "Nuestra parte de noche",
                    "Mariana Enriquez",
                    "Sinopsis",
                    672,
                    2019,
                    List.of("Horror"),
                    null,
                    new com.lectometro.readingwrapped.catalog.CatalogController.MarkAsReadDto(
                            true, LocalDate.of(2026, 8, 15), 5)
            );
            catalogService.createCommunityBook(userId, req);

            // Antes del commit NO debe haberse disparado el hilo @Async
            assertFalse(invalidated.get(), "No debe invalidar caché antes del commit");
            assertFalse(recalculated.get(), "No debe disparar @Async antes del commit");

            // Al completar el commit, se dispara la sincronización afterCommit
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            assertTrue(invalidated.get(), "Debe invalidar caché tras el commit");
            assertTrue(recalculated.get(), "Debe recalcular Wrapped tras el commit");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}

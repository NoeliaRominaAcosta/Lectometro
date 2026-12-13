package com.lectometro.readingwrapped.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lectometro.readingwrapped.analytics.AnalyticsService;
import com.lectometro.readingwrapped.catalog.BookDto;
import com.lectometro.readingwrapped.catalog.CatalogService;
import com.lectometro.readingwrapped.shared.RedisLockSupport;
import io.awspring.cloud.sqs.annotation.SqsListener;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.io.Reader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

@Component
@ConditionalOnProperty(name = "app.worker.enabled", havingValue = "true", matchIfMissing = true)
public class ImportWorkerListener {

    private static final Logger log = LoggerFactory.getLogger(ImportWorkerListener.class);
    private static final Duration WORKER_LOCK_TTL = Duration.ofMinutes(10);

    private final ObjectMapper objectMapper;
    private final S3Client s3Client;
    private final ImportJobRepository importJobRepository;
    private final IngestionService ingestionService;
    private final CatalogService catalogService;
    private final AnalyticsService analyticsService;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final List<CsvFormatParser> csvParsers;

    public ImportWorkerListener(
            ObjectMapper objectMapper,
            S3Client s3Client,
            ImportJobRepository importJobRepository,
            IngestionService ingestionService,
            CatalogService catalogService,
            AnalyticsService analyticsService,
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            List<CsvFormatParser> csvParsers) {
        this.objectMapper = objectMapper;
        this.s3Client = s3Client;
        this.importJobRepository = importJobRepository;
        this.ingestionService = ingestionService;
        this.catalogService = catalogService;
        this.analyticsService = analyticsService;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.csvParsers = csvParsers;
    }

    @SqsListener("${app.aws.sqs.imports-queue:reading-imports-queue}")
    public void onS3ImportEvent(String rawMessage) throws Exception {
        JsonNode root = objectMapper.readTree(rawMessage);
        JsonNode records = root.path("Records");

        if (!records.isArray() || records.isEmpty()) {
            // Evento de prueba S3:TestEvent se ignora si viene de S3 notification setup
            if ("s3:TestEvent".equals(root.path("Event").asText())) {
                log.info("Ignorando s3:TestEvent inicial de S3");
                return;
            }
            throw new IllegalArgumentException("Mensaje SQS inválido: no contiene Records[]");
        }

        for (JsonNode record : records) {
            String bucket = record.path("s3").path("bucket").path("name").asText("");
            String rawKey = record.path("s3").path("object").path("key").asText("");
            String s3Key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);

            processSingleS3Object(bucket, s3Key);
        }
    }

    private void processSingleS3Object(String bucket, String s3Key) {
        // 1. Validar formato estricto de s3Key: uploads/{userId}/{jobId}.csv
        // Si es un Poison Pill (DoD 4: POISON_PILL_INVALID_KEY//...), lanzar excepción para que SQS reintente 3 veces y derive a DLQ
        String[] parts = s3Key.split("/");
        if (parts.length != 3 || !"uploads".equals(parts[0]) || !parts[2].endsWith(".csv")) {
            log.error("Poison Pill o clave S3 malformada detectada: '{}'. Lanzando excepción para reintento / DLQ.", s3Key);
            throw new IllegalArgumentException("Formato de s3Key inválido: " + s3Key);
        }

        UUID userId;
        UUID jobId;
        try {
            userId = UUID.fromString(parts[1]);
            jobId = UUID.fromString(parts[2].substring(0, parts[2].length() - 4));
        } catch (IllegalArgumentException e) {
            log.error("UUID inválido en s3Key '{}'. Lanzando excepción para DLQ.", s3Key);
            throw new IllegalArgumentException("UUID malformado en s3Key: " + s3Key, e);
        }

        Optional<ImportJobDto> jobOpt = importJobRepository.findById(jobId);
        if (jobOpt.isEmpty()) {
            throw new IllegalStateException("ImportJob no existe en PostgreSQL: " + jobId);
        }
        ImportJobDto job = jobOpt.get();

        // 2. Lock de ejecución del worker para evitar procesamiento concurrente duplicado (at-least-once delivery)
        String workerExecLockKey = "import:worker:exec:" + userId + ":" + job.fileSha256();
        Boolean acquired = redisTemplate.opsForValue()
                .setIfAbsent(workerExecLockKey, jobId.toString(), WORKER_LOCK_TTL);
        if (Boolean.FALSE.equals(acquired)) {
            log.info("Lock activo para user={} sha256={}. Descartando mensaje duplicado.", userId, job.fileSha256());
            return;
        }

        boolean releaseUploadLockInFinally = false;
        int totalRows = 0;
        int processedRows = 0;
        int failedRows = 0;
        List<ImportJobDto.RowErrorDetail> rowErrors = new ArrayList<>();
        Set<Integer> affectedYears = new HashSet<>();

        try {
            if (job.status() != ImportJobStatus.PENDING) {
                log.info("El job {} ya no está en estado PENDING (actual: {}). Omitiendo.", jobId, job.status());
                return;
            }

            GetObjectRequest getReq = GetObjectRequest.builder()
                    .bucket(bucket)
                    .key(s3Key)
                    .build();

            // Abrimos el stream S3 antes de pasar a PROCESSING: si hay un fallo transitorio de S3/red,
            // el job sigue PENDING y SQS reintenta automáticamente hasta maxReceiveCount (DLQ).
            ResponseInputStream<GetObjectResponse> s3Stream;
            try {
                s3Stream = s3Client.getObject(getReq);
            } catch (NoSuchKeyException noSuchKey) {
                log.error("Archivo S3 no encontrado para job {}: {}", jobId, s3Key);
                importJobRepository.finalizeJob(
                        jobId,
                        ImportJobStatus.PENDING,
                        ImportJobStatus.FAILED,
                        0,
                        0,
                        0,
                        List.of(new ImportJobDto.RowErrorDetail(0, s3Key, "Archivo CSV no encontrado en S3"))
                );
                releaseUploadLockInFinally = true;
                return;
            }

            // Guardas de transición: PENDING -> PROCESSING
            if (!importJobRepository.transitionStatus(jobId, ImportJobStatus.PENDING, ImportJobStatus.PROCESSING)) {
                try {
                    s3Stream.close();
                } catch (Exception ignored) {
                }
                log.info("El job {} ya fue tomado por otro worker. Omitiendo.", jobId);
                return;
            }

            releaseUploadLockInFinally = true;

            try (s3Stream;
                 InputStream cleanStream = stripUtf8Bom(s3Stream);
                 Reader reader = new InputStreamReader(cleanStream, StandardCharsets.UTF_8);
                 CSVParser csvParser = CSVFormat.DEFAULT.builder()
                         .setHeader()
                         .setSkipHeaderRecord(true)
                         .setIgnoreEmptyLines(true)
                         .setTrim(true)
                         .build()
                         .parse(reader)) {

                Set<String> headers = csvParser.getHeaderMap().keySet();
                CsvFormatParser strategy = selectParserStrategy(headers, job.sourceFormat());

                int rowNum = 0;
                for (CSVRecord csvRecord : csvParser) {
                    rowNum++;
                    totalRows++;

                    try {
                        ParsedBookRow parsed = strategy.parseRecord(rowNum, csvRecord);
                        if (!parsed.shouldProcess()) {
                            continue;
                        }

                        // Enriquecimiento resiliente (Cache-Aside + OpenLibrary con Circuit Breaker)
                        BookDto book = catalogService.resolveOrEnrichBook(
                                parsed.rawIsbn13(),
                                parsed.rawIsbn10(),
                                parsed.title(),
                                parsed.author(),
                                parsed.pageCount(),
                                parsed.publishYear()
                        );

                        // Persistencia con Idempotencia Dura: ON CONFLICT (user_id, book_id, date_read) DO UPDATE
                        upsertUserRead(userId, book.id(), parsed);
                        affectedYears.add(parsed.dateRead().getYear());
                        processedRows++;

                    } catch (CsvRowParseException rowEx) {
                        failedRows++;
                        if (rowErrors.size() < 100) {
                            rowErrors.add(new ImportJobDto.RowErrorDetail(
                                    rowEx.getRowNumber(),
                                    rowEx.getRawIdentifier(),
                                    rowEx.getMessage()
                            ));
                        }
                    } catch (Exception unexpectedRowEx) {
                        failedRows++;
                        log.warn("Error procesando fila {} del job {}: {}", rowNum, jobId, unexpectedRowEx.getMessage());
                        if (rowErrors.size() < 100) {
                            rowErrors.add(new ImportJobDto.RowErrorDetail(
                                    rowNum,
                                    "ROW-" + rowNum,
                                    unexpectedRowEx.getMessage() != null ? unexpectedRowEx.getMessage() : "Error inesperado"
                            ));
                        }
                    }

                    // Actualizar progreso en DB cada 25 filas para que el polling vea avance sin saturar I/O
                    if (totalRows % 25 == 0) {
                        importJobRepository.updateProgress(jobId, totalRows, processedRows, failedRows);
                    }
                }
            } catch (Exception fatalEx) {
                log.error("Fallo fatal procesando job {}: {}", jobId, fatalEx.getMessage(), fatalEx);
                importJobRepository.finalizeJob(
                        jobId,
                        ImportJobStatus.PROCESSING,
                        ImportJobStatus.FAILED,
                        totalRows,
                        processedRows,
                        failedRows,
                        List.of(new ImportJobDto.RowErrorDetail(0, s3Key, "Error fatal: " + fatalEx.getMessage()))
                );
                return;
            }

            // 4. Pre-cálculo CQRS del Wrapped anual para todos los años con lecturas efectivamente procesadas
            try {
                for (Integer year : affectedYears) {
                    analyticsService.recalculateAndCacheWrapped(userId, year);
                }
            } catch (Exception analyticsEx) {
                log.error("Fallo recalculando/guardando Wrapped para job {}: {}", jobId, analyticsEx.getMessage(), analyticsEx);
                List<ImportJobDto.RowErrorDetail> finalErrors = new ArrayList<>(rowErrors);
                finalErrors.add(new ImportJobDto.RowErrorDetail(
                        0, s3Key, "Error guardando snapshot anual de Wrapped: " + analyticsEx.getMessage()));
                importJobRepository.finalizeJob(
                        jobId,
                        ImportJobStatus.PROCESSING,
                        ImportJobStatus.FAILED,
                        totalRows,
                        processedRows,
                        failedRows,
                        finalErrors
                );
                return;
            }

            ImportJobStatus finalStatus = ImportJobStatus.resolveFinalStatus(processedRows, failedRows);
            importJobRepository.finalizeJob(
                    jobId,
                    ImportJobStatus.PROCESSING,
                    finalStatus,
                    totalRows,
                    processedRows,
                    failedRows,
                    rowErrors
            );
            log.info("Job {} finalizado con estado {} (procesadas={}, fallidas={})",
                    jobId, finalStatus, processedRows, failedRows);

        } finally {
            if (releaseUploadLockInFinally) {
                ingestionService.releaseUploadLock(userId, job.fileSha256(), jobId);
            }
            RedisLockSupport.releaseIfOwner(redisTemplate, workerExecLockKey, jobId.toString());
        }
    }

    /**
     * Remueve el BOM UTF-8 (0xEF 0xBB 0xBF) en streaming sin cargar el archivo en memoria.
     * Evita que encabezados como "\uFEFFBook Id" o "\uFEFFTitle" rompan el mapeo de columnas CSV.
     */
    public static InputStream stripUtf8Bom(InputStream input) throws IOException {
        PushbackInputStream pushback = new PushbackInputStream(input, 3);
        byte[] bom = new byte[3];
        int read = 0;
        while (read < 3) {
            int n = pushback.read(bom, read, 3 - read);
            if (n == -1) {
                break;
            }
            read += n;
        }
        if (read == 3
                && (bom[0] & 0xFF) == 0xEF
                && (bom[1] & 0xFF) == 0xBB
                && (bom[2] & 0xFF) == 0xBF) {
            return pushback;
        }
        if (read > 0) {
            pushback.unread(bom, 0, read);
        }
        return pushback;
    }

    public CsvFormatParser selectParserStrategy(Set<String> headers) {
        return selectParserStrategy(headers, "AUTO");
    }

    public CsvFormatParser selectParserStrategy(Set<String> headers, String declaredSourceFormat) {
        if (declaredSourceFormat != null
                && !declaredSourceFormat.isBlank()
                && !"AUTO".equalsIgnoreCase(declaredSourceFormat)) {
            CsvFormatParser declared = csvParsers.stream()
                    .filter(p -> declaredSourceFormat.equalsIgnoreCase(p.formatCode()))
                    .findFirst()
                    .orElseThrow(() -> new UnsupportedCsvFormatException(
                            "Formato CSV declarado no soportado: " + declaredSourceFormat));
            if (!declared.supportsHeaders(headers)) {
                throw new UnsupportedCsvFormatException(
                        "Las cabeceras del CSV no coinciden con el formato declarado '" + declaredSourceFormat
                                + "'. Cabeceras detectadas: " + headers);
            }
            return declared;
        }
        return csvParsers.stream()
                .filter(p -> p.supportsHeaders(headers))
                .findFirst()
                .orElseThrow(() -> new UnsupportedCsvFormatException(
                        "Formato CSV no soportado. Cabeceras detectadas: " + headers));
    }

    private void upsertUserRead(UUID userId, UUID bookId, ParsedBookRow parsed) {
        Integer pages = parsed.pageCount();
        Integer rating = parsed.userRating();

        jdbcTemplate.update(
                """
                INSERT INTO user_reads (id, user_id, book_id, date_read, user_rating, pages_read)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (user_id, book_id, date_read) DO UPDATE SET
                    user_rating = COALESCE(EXCLUDED.user_rating, user_reads.user_rating),
                    pages_read = COALESCE(EXCLUDED.pages_read, user_reads.pages_read)
                """,
                UUID.randomUUID(),
                userId,
                bookId,
                java.sql.Date.valueOf(parsed.dateRead()),
                rating,
                pages
        );
    }
}

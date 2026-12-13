package com.lectometro.readingwrapped.ingestion;

import com.lectometro.readingwrapped.shared.UserContextResolver;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/imports")
@ConditionalOnProperty(name = "app.api.enabled", havingValue = "true", matchIfMissing = true)
public class ImportController {

    private final IngestionService ingestionService;
    private final UserContextResolver userContextResolver;

    public ImportController(IngestionService ingestionService, UserContextResolver userContextResolver) {
        this.ingestionService = ingestionService;
        this.userContextResolver = userContextResolver;
    }

    public record PresignedUrlRequest(
            @NotBlank(message = "fileName es obligatorio")
            String fileName,

            @NotBlank(message = "fileSha256 es obligatorio")
            @Pattern(regexp = "^[a-fA-F0-9]{64}$", message = "fileSha256 debe ser un hash SHA-256 hexadecimal de 64 caracteres")
            String fileSha256,

            @Positive(message = "fileSizeBytes debe ser mayor a 0")
            @Max(value = 5242880, message = "El archivo CSV no puede superar 5 MB (5242880 bytes)")
            long fileSizeBytes,

            @Pattern(
                    regexp = "(?i)^(GOODREADS|STORYGRAPH|AUTO)$",
                    message = "sourceFormat debe ser GOODREADS, STORYGRAPH o AUTO")
            String sourceFormat
    ) {}

    @PostMapping("/presigned-url")
    public ResponseEntity<IngestionService.PresignedUrlResponse> requestPresignedUrl(
            @RequestHeader(value = "X-User-Id", required = false) String xUserId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody PresignedUrlRequest request) {

        UUID userId = userContextResolver.resolveUserId(xUserId, authorization);
        IngestionService.PresignedUrlResult result = ingestionService.requestPresignedUrl(
                userId,
                request.fileName(),
                request.fileSha256(),
                request.fileSizeBytes(),
                request.sourceFormat() != null ? request.sourceFormat().toUpperCase() : "AUTO"
        );

        HttpStatus status = result.conflict() ? HttpStatus.CONFLICT : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(result.response());
    }

    @GetMapping("/{jobId}/status")
    public ImportJobDto getJobStatus(
            @PathVariable UUID jobId,
            @RequestHeader(value = "X-User-Id", required = false) String xUserId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        UUID userId = userContextResolver.resolveUserId(xUserId, authorization);
        return ingestionService.getJobStatus(jobId, userId);
    }
}

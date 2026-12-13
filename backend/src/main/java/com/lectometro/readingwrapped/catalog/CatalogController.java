package com.lectometro.readingwrapped.catalog;

import com.lectometro.readingwrapped.shared.UserContextResolver;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/catalog/books")
@ConditionalOnProperty(name = "app.api.enabled", havingValue = "true", matchIfMissing = true)
public class CatalogController {

    private final CatalogService catalogService;
    private final UserContextResolver userContextResolver;

    public CatalogController(CatalogService catalogService, UserContextResolver userContextResolver) {
        this.catalogService = catalogService;
        this.userContextResolver = userContextResolver;
    }

    @GetMapping("/search")
    public List<BookDto> searchBooks(@RequestParam(name = "q", defaultValue = "") String query) {
        return catalogService.searchBooks(query);
    }

    public record CoverUploadUrlRequest(
            String bookId,
            @NotBlank(message = "contentType es obligatorio") String contentType,
            @Positive @Max(value = 1048576, message = "fileSizeBytes no puede superar 1 MB") long fileSizeBytes
    ) {}

    @PostMapping("/cover-upload-url")
    @ResponseStatus(HttpStatus.CREATED)
    public CatalogService.CoverUploadUrlResponse requestCoverUploadUrl(
            @RequestHeader(value = "X-User-Id", required = false) String xUserId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody CoverUploadUrlRequest request) {
        userContextResolver.resolveUserId(xUserId, authorization);
        return catalogService.generateCoverUploadUrl(
                request.bookId(), request.contentType(), request.fileSizeBytes());
    }

    public record MarkAsReadDto(
            Boolean enabled,
            LocalDate dateRead,
            @Min(1) @Max(5) Integer userRating
    ) {}

    public record CreateCommunityBookRequest(
            String isbn,
            @NotBlank(message = "El título es obligatorio") String title,
            @NotBlank(message = "El autor es obligatorio") String author,
            String description,
            @Positive Integer pageCount,
            @Min(value = 1000, message = "publishYear debe ser mayor o igual a 1000")
            @Max(value = 2100, message = "publishYear no puede superar 2100")
            Integer publishYear,
            List<String> genres,
            @Pattern(
                    regexp = "^$|^https?://[^\\s]{1,990}$",
                    message = "coverUrl debe ser una URL http:// o https:// válida")
            String coverUrl,
            @Valid MarkAsReadDto markAsRead
    ) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public BookDto createCommunityBook(
            @RequestHeader(value = "X-User-Id", required = false) String xUserId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody CreateCommunityBookRequest request) {

        UUID userId = userContextResolver.resolveUserId(xUserId, authorization);
        return catalogService.createCommunityBook(userId, request);
    }
}

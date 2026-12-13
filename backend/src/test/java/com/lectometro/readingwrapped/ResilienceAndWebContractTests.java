package com.lectometro.readingwrapped;

import com.lectometro.readingwrapped.analytics.AnalyticsService;
import com.lectometro.readingwrapped.analytics.WrappedController;
import com.lectometro.readingwrapped.catalog.BookEnrichmentStatus;
import com.lectometro.readingwrapped.catalog.CatalogController;
import com.lectometro.readingwrapped.catalog.CatalogService;
import com.lectometro.readingwrapped.catalog.OpenLibraryClient;
import com.lectometro.readingwrapped.ingestion.ImportController;
import com.lectometro.readingwrapped.ingestion.IngestionService;
import com.lectometro.readingwrapped.shared.AuthController;
import com.lectometro.readingwrapped.shared.GlobalExceptionHandler;
import com.lectometro.readingwrapped.shared.ResourceNotFoundException;
import com.lectometro.readingwrapped.shared.UserContextResolver;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.github.resilience4j.springboot3.ratelimiter.autoconfigure.RateLimiterAutoConfiguration;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ResilienceAndWebContractTests {

    @Configuration
    static class ResilienceTestConfig {
        @Bean
        RestClient.Builder testRestClientBuilder() {
            return RestClient.builder();
        }

        @Bean
        MockRestServiceServer mockOpenLibraryServer(RestClient.Builder builder) {
            return MockRestServiceServer.bindTo(builder).build();
        }

        @Bean
        OpenLibraryClient openLibraryClient(RestClient.Builder builder, MockRestServiceServer server) {
            return new OpenLibraryClient(builder.baseUrl("https://openlibrary.test").build());
        }
    }

    private ApplicationContextRunner resilienceContextRunner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        AopAutoConfiguration.class,
                        CircuitBreakerAutoConfiguration.class,
                        RetryAutoConfiguration.class,
                        RateLimiterAutoConfiguration.class,
                        ResilienceTestConfig.class
                )
                .withPropertyValues(
                        "resilience4j.circuitbreaker.circuitBreakerAspectOrder=1",
                        "resilience4j.circuitbreaker.instances.openLibraryApi.slidingWindowType=COUNT_BASED",
                        "resilience4j.circuitbreaker.instances.openLibraryApi.slidingWindowSize=20",
                        "resilience4j.circuitbreaker.instances.openLibraryApi.minimumNumberOfCalls=10",
                        "resilience4j.circuitbreaker.instances.openLibraryApi.failureRateThreshold=50",
                        "resilience4j.circuitbreaker.instances.openLibraryApi.recordExceptions[0]=org.springframework.web.client.HttpServerErrorException",
                        "resilience4j.circuitbreaker.instances.openLibraryApi.recordExceptions[1]=org.springframework.web.client.ResourceAccessException",
                        "resilience4j.circuitbreaker.instances.openLibraryApi.recordExceptions[2]=org.springframework.web.client.HttpClientErrorException$TooManyRequests",
                        "resilience4j.retry.retryAspectOrder=2",
                        "resilience4j.retry.instances.openLibraryApi.maxAttempts=3",
                        "resilience4j.retry.instances.openLibraryApi.waitDuration=10ms",
                        "resilience4j.retry.instances.openLibraryApi.retryExceptions[0]=org.springframework.web.client.HttpServerErrorException",
                        "resilience4j.retry.instances.openLibraryApi.retryExceptions[1]=org.springframework.web.client.ResourceAccessException",
                        "resilience4j.retry.instances.openLibraryApi.retryExceptions[2]=org.springframework.web.client.HttpClientErrorException$TooManyRequests",
                        "resilience4j.ratelimiter.rateLimiterAspectOrder=3",
                        "resilience4j.ratelimiter.instances.openLibraryApi.limitForPeriod=50",
                        "resilience4j.ratelimiter.instances.openLibraryApi.limitRefreshPeriod=1s",
                        "resilience4j.ratelimiter.instances.openLibraryApi.timeoutDuration=3s"
                );
    }

    @Test
    void testResilience4jRetriesBeforeCircuitBreakerFallbackAndHandles429And404() {
        resilienceContextRunner().run(context -> {
            OpenLibraryClient client = context.getBean(OpenLibraryClient.class);
            MockRestServiceServer server = context.getBean(MockRestServiceServer.class);
            CircuitBreakerRegistry cbRegistry = context.getBean(CircuitBreakerRegistry.class);
            CircuitBreaker cb = cbRegistry.circuitBreaker("openLibraryApi");

            String isbnOk = "9780441172719";
            String urlOk = "https://openlibrary.test/api/books?bibkeys=ISBN:" + isbnOk + "&format=json&jscmd=data";

            // 1. 503 + 429 + 200 -> Retry reintenta 3 veces antes del fallback de CircuitBreaker y devuelve ENRICHED
            server.expect(once(), requestTo(urlOk)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
            server.expect(once(), requestTo(urlOk)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
            server.expect(once(), requestTo(urlOk)).andRespond(withSuccess(
                    """
                    {
                      "ISBN:9780441172719": {
                        "title": "Dune",
                        "number_of_pages": 688,
                        "subjects": [{"name": "Science Fiction"}]
                      }
                    }
                    """,
                    MediaType.APPLICATION_JSON));

            OpenLibraryClient.ExternalBookMetadata enriched =
                    client.fetchByIsbn(isbnOk, "Dune", "Frank Herbert", null, 1965);
            assertEquals(BookEnrichmentStatus.ENRICHED, enriched.enrichmentStatus());
            assertEquals(688, enriched.pageCount());
            assertEquals(0, cb.getMetrics().getNumberOfFailedCalls());
            server.verify();

            // 2. 429 x3 -> agota los 3 intentos, CircuitBreaker registra 1 fallo y aplica fallback PENDING_RETRY
            server.reset();
            String isbn429 = "9780000000429";
            String url429 = "https://openlibrary.test/api/books?bibkeys=ISBN:" + isbn429 + "&format=json&jscmd=data";
            server.expect(times(3), requestTo(url429)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

            OpenLibraryClient.ExternalBookMetadata pendingRetry =
                    client.fetchByIsbn(isbn429, "Rate Limited", "Author", 300, 2020);
            assertEquals(BookEnrichmentStatus.PENDING_RETRY, pendingRetry.enrichmentStatus());
            assertEquals(1, cb.getMetrics().getNumberOfFailedCalls());
            server.verify();

            // 3. 404 -> NO reintenta (solo 1 llamada), NO cuenta como fallo en CB y devuelve NOT_APPLICABLE
            server.reset();
            String isbn404 = "9780000000404";
            String url404 = "https://openlibrary.test/api/books?bibkeys=ISBN:" + isbn404 + "&format=json&jscmd=data";
            server.expect(once(), requestTo(url404)).andRespond(withStatus(HttpStatus.NOT_FOUND));

            OpenLibraryClient.ExternalBookMetadata notFound =
                    client.fetchByIsbn(isbn404, "Missing", "Author", 200, 2021);
            assertEquals(BookEnrichmentStatus.NOT_APPLICABLE, notFound.enrichmentStatus());
            assertEquals(1, cb.getMetrics().getNumberOfFailedCalls());
            server.verify();
        });
    }

    @Test
    void testGlobalExceptionHandlerReturnsRfc7807For401And400And404() throws Exception {
        UserContextResolver userContextResolver = new UserContextResolver("test-secret-for-mvc-2026");
        IngestionService ingestionService = mock(IngestionService.class);
        when(ingestionService.getJobStatus(any(UUID.class), any(UUID.class)))
                .thenThrow(new ResourceNotFoundException("Import job no encontrado"));

        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ImportController(ingestionService, userContextResolver))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        // 1. JWT inválido -> 401 Unauthorized (RFC 7807 ProblemDetail)
        String badJwt = UserContextResolver.createSignedJwt(UUID.randomUUID(), 60, "wrong-secret");
        mockMvc.perform(get("/api/v1/imports/{jobId}/status", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + badJwt))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status", is(401)))
                .andExpect(jsonPath("$.title", is("No autorizado")));

        // 2. UUID inválido en path -> 400 Bad Request (RFC 7807)
        mockMvc.perform(get("/api/v1/imports/not-a-uuid/status"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status", is(400)));

        // 3. sourceFormat inválido -> 400 Bad Request con fieldErrors
        mockMvc.perform(post("/api/v1/imports/presigned-url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fileName": "export.csv",
                                  "fileSha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                                  "fileSizeBytes": 1024,
                                  "sourceFormat": "INVALID_FORMAT"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.sourceFormat").exists());

        // 4. Job no encontrado / sin ownership -> 404 Not Found
        mockMvc.perform(get("/api/v1/imports/{jobId}/status", UUID.randomUUID())
                        .header("X-User-Id", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status", is(404)));
    }

    @Test
    void testP1SecurityAndValidationContractsAcrossControllers() throws Exception {
        String prodSecret = "super-strong-production-hmac-secret-key-2026-32bytes+";
        UserContextResolver strictResolver = new UserContextResolver(prodSecret, true);

        CatalogService catalogService = mock(CatalogService.class);
        when(catalogService.generateCoverUploadUrl(any(), any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(new CatalogService.CoverUploadUrlResponse(
                        "https://s3.test/covers/abc.webp", "https://cdn.test/covers/abc.webp", 300));
        AnalyticsService analyticsService = mock(AnalyticsService.class);

        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(
                        new CatalogController(catalogService, strictResolver),
                        new WrappedController(analyticsService, strictResolver),
                        new AuthController(strictResolver, 3600L)
                )
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        // 1. /auth/guest-session funciona sin headers incluso en modo estricto
        mockMvc.perform(post("/api/v1/auth/guest-session"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").exists())
                .andExpect(jsonPath("$.token").exists())
                .andExpect(jsonPath("$.signedGuestId").exists());

        // 2. /catalog/books/cover-upload-url sin sesión en modo estricto -> 401 Unauthorized
        mockMvc.perform(post("/api/v1/catalog/books/cover-upload-url")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "contentType": "image/webp",
                                  "fileSizeBytes": 2048
                                }
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status", is(401)));

        // 3. /catalog/books/cover-upload-url con JWT firmado válido -> 201 Created
        String validJwt = strictResolver.createSignedJwt(UUID.randomUUID(), 600);
        mockMvc.perform(post("/api/v1/catalog/books/cover-upload-url")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "contentType": "image/webp",
                                  "fileSizeBytes": 2048
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.publicCoverUrl", is("https://cdn.test/covers/abc.webp")));

        // 4. /catalog/books rechaza coverUrl maliciosa (javascript:) y publishYear fuera de rango -> 400
        mockMvc.perform(post("/api/v1/catalog/books")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Libro Test",
                                  "author": "Autor Test",
                                  "publishYear": 9999,
                                  "coverUrl": "javascript:alert(1)"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.coverUrl").exists())
                .andExpect(jsonPath("$.fieldErrors.publishYear").exists());

        // 5. /wrapped/{year} y /{year}/share rechazan años fuera de rango [1900..2100] -> 400
        mockMvc.perform(get("/api/v1/wrapped/99999")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status", is(400)));

        mockMvc.perform(post("/api/v1/wrapped/1800/share")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status", is(400)));
    }
}

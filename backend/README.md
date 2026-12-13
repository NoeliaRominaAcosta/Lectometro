# Reading Wrapped — Backend (Lectómetro)

Motor backend para **Reading Wrapped y Análisis de Hábitos Lectores**, construido con **Java 21** y **Spring Boot 3.3.5** bajo una arquitectura de **Monolito Modular** orientada a eventos, streaming CSV y CQRS ligero.

La especificación técnica completa se encuentra en [BACKEND_SPEC.md](./BACKEND_SPEC.md).

---

## 1. Arquitectura y Stack Implementado

* **Runtime y Framework:** Java 21 (Virtual Threads habilitados con `spring.threads.virtual.enabled=true`), Spring Boot 3.3.5.
* **Base de Datos y Migraciones:** PostgreSQL + Flyway (`V1__initial_schema.sql`, `V2__books_trgm_search_index.sql` con índices GIN `pg_trgm`, `V3__books_enrichment_retry_tracking.sql` y `V4__import_jobs_source_format.sql`).
* **Caché y Locks Distribuidos:** Redis (`book:isbn:{isbn13}`, `import:lock:{userId}:{fileSha256}`, `import:worker:exec:{userId}:{fileSha256}`, `wrapped:{userId}:{year}`, `wrapped:share:{shareToken}`, `catalog:enrichment:retry:lock`).
* **Ingesta Asíncrona (AWS):** Spring Cloud AWS (`S3Presigner`, `S3Client` en streaming, `@SqsListener`) aplicando *Claim Check Pattern* + *Competing Consumers* + DLQ.
* **Resiliencia:** Resilience4j (`CircuitBreaker` → `Retry` con exponential backoff + jitter → `RateLimiter`) protegiendo la integración con OpenLibrary.
* **Errores Estándar:** RFC 7807 (`ProblemDetail`) centralizado en `GlobalExceptionHandler`.
* **Observabilidad:** Spring Boot Actuator (`/actuator/health/liveness`, `/actuator/health/readiness`, `metrics`, `circuitbreakers`, `circuitbreakerevents`).

### Estructura de Paquetes (`src/main/java/com/lectometro/readingwrapped/`)

| Paquete | Responsabilidad | Componentes principales |
| :--- | :--- | :--- |
| `ingestion` | Presigned URLs, estado de jobs, listener SQS y parseo CSV en streaming | `ImportController`, `IngestionService`, `ImportWorkerListener`, `ImportJobRepository`, `ImportJobStatus`, `GoodreadsCsvParser`, `StoryGraphCsvParser` |
| `catalog` | Catálogo global/comunitario, resolución ISBN, OpenLibrary y re-enriquecimiento | `CatalogController`, `CatalogService`, `Book`, `BookJdbcRepository`, `IsbnResolver`, `OpenLibraryClient`, `BookEnrichmentStatus`, `BookEnrichmentRetryWorker` |
| `analytics` | Cálculo del Wrapped anual, rachas, arquetipos y snapshots CQRS | `WrappedController`, `AnalyticsService`, `WrappedPayload` |
| `shared` | Configuración AWS/HTTP/CORS, sesión anónima/JWT/OAuth2 y manejo de errores | `AuthController`, `UserContextResolver`, `OAuth2JwtVerifier`, `AwsConfig`, `AppConfig`, `GlobalExceptionHandler` |

---

## 2. Endpoints REST Implementados (`/api/v1`)

### Autenticación y Sesiones Anónimas
* **`POST /api/v1/auth/guest-session`** (`201 Created`): Emite un `userId`, un `signedGuestId` (`<uuid>.<hmac>`) y un JWT HS256 (`token`) con expiración configurable. Si el cliente ya envía una sesión válida en `X-User-Id` o `Authorization`, conserva su `userId`.

### Ingesta de CSV
* **`POST /api/v1/imports/presigned-url`** (`201 Created` / `409 Conflict`): Valida `fileSha256`, `fileSizeBytes <= 5 MB` y `sourceFormat`; adquiere el lock de idempotencia en Redis (`import:lock:{userId}:{fileSha256}`, TTL 10 min) y devuelve una Presigned URL S3 válida por 300s con clave `uploads/{userId}/{jobId}.csv`. Si ya existe una importación activa para ese hash, responde `409 Conflict` con el `jobId` en curso.
* **`GET /api/v1/imports/{jobId}/status`** (`200 OK`): Devuelve estado (`PENDING`, `PROCESSING`, `COMPLETED`, `PARTIAL_SUCCESS`, `FAILED`), métricas de progreso y detalle de filas fallidas (validando ownership del usuario).

### Reading Wrapped (CQRS)
* **`GET /api/v1/wrapped/{year}`** (`200 OK`): Sirve el snapshot anual desde Redis (`wrapped:{userId}:{year}`, TTL 24h) o PostgreSQL (`wrapped_snapshots`). Si existen lecturas para ese año sin snapshot generado, lo calcula y cachea al vuelo.
* **`POST /api/v1/wrapped/{year}/share`** (`200 OK`): Genera o recupera el `shareToken` y `shareUrl` público de solo lectura.
* **`GET /api/v1/wrapped/shared/{shareToken}`** (`200 OK`): Devuelve el Wrapped público compartido (cacheado en Redis bajo `wrapped:share:{shareToken}`).

### Catálogo Comunitario
* **`GET /api/v1/catalog/books/search?q={query}`** (`200 OK`): Busca libros por título, autor o ISBN usando índices `idx_books_title_author` y GIN `pg_trgm`.
* **`POST /api/v1/catalog/books/cover-upload-url`** (`201 Created`): Emite una Presigned URL S3 (`covers/{bookId}.{ext}`, 300s) para imágenes `image/webp`, `image/jpeg` o `image/png` (`<= 1 MB`) y devuelve la URL pública de CDN.
* **`POST /api/v1/catalog/books`** (`201 Created`): Registra/actualiza un libro comunitario (`source = 'COMMUNITY'`) de forma transaccional, calienta Redis (`book:isbn:{isbn13}`, TTL 30 días) y, si `markAsRead.enabled == true`, hace upsert en `user_reads` y dispara tras el commit (`afterCommit`) la invalidación y recálculo `@Async` del Wrapped del año correspondiente.

---

## 3. Workers y Lógica de Dominio Implementada

### Worker de Importación (`ImportWorkerListener`)
1. Escucha eventos `s3:ObjectCreated` en la cola SQS `reading-imports-queue` (ignora `s3:TestEvent` y lanza excepción ante claves malformadas/poison pills para reintento y derivación a DLQ).
2. Adquiere lock de ejecución `import:worker:exec:{userId}:{fileSha256}` (TTL 10 min) y aplica transición optimista en PostgreSQL (`PENDING → PROCESSING`).
3. Descarga el archivo desde S3 en streaming (`ResponseInputStream` → Apache Commons CSV) sin cargar el CSV completo en memoria.
4. Selecciona automáticamente la estrategia de parseo según las cabeceras:
   * **`GoodreadsCsvParser`**: filtra `Exclusive Shelf = read` con `Date Read` válido, limpia ISBNs `="978..."`.
   * **`StoryGraphCsvParser`**: filtra `Read Status = read`, soporta fechas simples, rangos ISO/slash y relecturas separadas por coma.
5. Enriquecimiento *Cache-Aside* (Redis → PostgreSQL → OpenLibrary protegido por Resilience4j) y fallback `CSV_FALLBACK` (`PENDING_RETRY` ante fallos temporales `503`/`429`/timeout/Circuit Breaker abierto; `NOT_APPLICABLE` ante `404` o `SYNTH-*`).
6. Persiste lecturas con idempotencia dura en `user_reads`, pre-calcula `wrapped_snapshots` para cada año afectado y finaliza el job (`COMPLETED`, `PARTIAL_SUCCESS` o `FAILED`).

### Worker de Re-enriquecimiento (`BookEnrichmentRetryWorker`)
* Ejecuta periódicamente (`app.catalog.enrichment-retry.fixed-delay-ms`, default 60s) con lock distribuido en Redis (`catalog:enrichment:retry:lock`) para reintentar lotes de libros con `needs_enrichment = true` (`PENDING_RETRY`), transicionándolos a `ENRICHED` o `NOT_APPLICABLE` según la respuesta de OpenLibrary.

### Reglas Determinísticas de Arquetipo Lector (`AnalyticsService`)
Evaluadas en orden estricto de prioridad (1 a 6):
1. `TOME_DEVOURER` (`avgPages >= 500` y `totalBooks >= 10`)
2. `SPRINTER_READER` (`totalBooks >= 50` y `avgPages < 280`)
3. `GENRE_SPECIALIST` (`topGenre.percentage >= 60.0`)
4. `AUTHOR_LOYALIST` (`topAuthor.booksRead >= 5`)
5. `HARSH_CRITIC` (`averageRatingGiven <= 2.8`)
6. `ECLECTIC_EXPLORER` (default)

---

## 4. Defensa Anti-Duplicados en 4 Capas

Tanto las importaciones CSV como las altas manuales en el Catálogo Comunitario evitan duplicar libros (`books`) y lecturas (`user_reads`) mediante 4 capas:

1. **Identificador Único Determinístico (`IsbnResolver`):**
   * Limpia caracteres de exportación de Goodreads (`="9780441172719"` → `9780441172719`).
   * Convierte ISBN-10 a ISBN-13 (`0441172717` → `9780441172719`).
   * Si no existe ISBN, genera un código sintético determinístico `SYNTH-{14_chars_sha256}` normalizando título y autor (minúsculas, sin acentos ni espacios duplicados).
2. **Búsqueda Previa y Cache-Aside:**
   * En alta manual: `GET /api/v1/catalog/books/search?q=...` permite localizar libros existentes antes de crearlos.
   * En el worker: `CatalogService.resolveOrEnrichBook` consulta primero Redis (`book:isbn:{isbn13}`) y luego PostgreSQL antes de llamar a OpenLibrary.
3. **Restricción `UNIQUE (isbn13)` + Upsert con `COALESCE`:**
   * `books.isbn13` es `UNIQUE` en PostgreSQL.
   * `BookJdbcRepository.upsertBook` ejecuta `INSERT ... ON CONFLICT (isbn13) DO UPDATE` usando `COALESCE` para rellenar solo campos faltantes sin sobrescribir portadas o descripciones existentes (y actualizando géneros/páginas fallback cuando llega enriquecimiento real de `OPEN_LIBRARY` o `COMMUNITY`).
4. **Idempotencia Dura en Lecturas (`user_reads`):**
   * Clave única `uk_user_book_date UNIQUE (user_id, book_id, date_read)` con `ON CONFLICT DO UPDATE`, evitando duplicados ante re-subidas o entregas duplicadas de SQS.

---

## 5. Uso de Redis (Caché Distribuida y Locks)

Redis cumple dos funciones principales en el backend: **caché distribuida de lectura rápida** (con degradación elegante hacia PostgreSQL si Redis no responde) y **locks distribuidos (`SETNX`)** liberados de forma atómica vía script Lua (`RedisLockSupport.releaseIfOwner`).

### Caché Distribuida

| Clave | TTL | Propósito | Componente |
| :--- | :--- | :--- | :--- |
| `book:isbn:{isbn13}` | **30 días** | **Cache-Aside del catálogo:** almacena el JSON del libro resuelto (portada, descripción, géneros, páginas) para responder en ~1 ms y evitar llamadas repetidas a PostgreSQL y OpenLibrary (rate-limited a 5 req/s). | `CatalogService` |
| `wrapped:{userId}:{year}` | **24 horas** | **Lectura rápida CQRS del Wrapped anual:** entrega el snapshot pre-calculado en `< 2 ms` sin ejecutar `JOIN`/`GROUP BY`. Se invalida al registrar lecturas manuales o al enriquecer libros pendientes. | `AnalyticsService` |
| `wrapped:share:{shareToken}` | **24 horas** | **Enlace público compartido:** sirve `GET /api/v1/wrapped/shared/{shareToken}` directamente desde memoria ante picos de tráfico. | `AnalyticsService` |

### Locks Distribuidos (`setIfAbsent` + Lua compare-and-delete)

| Clave | TTL | Propósito | Componente |
| :--- | :--- | :--- | :--- |
| `import:lock:{userId}:{fileSha256}` | **10 min** | **Idempotencia en subida:** evita que un usuario dispare múltiples importaciones simultáneas del mismo CSV (devuelve `409 Conflict` con el `jobId` en curso). | `IngestionService` |
| `import:worker:exec:{userId}:{fileSha256}` | **10 min** | **Protección contra entregas duplicadas de SQS:** evita que dos réplicas del worker procesen el mismo archivo a la vez (*at-least-once delivery*). | `ImportWorkerListener` |
| `catalog:enrichment:retry:lock` | **55 seg** | **Exclusión mutua del job `@Scheduled`:** garantiza que solo una instancia del worker ejecute cada ciclo de reintento de libros `PENDING_RETRY` contra OpenLibrary. | `BookEnrichmentRetryWorker` |

---

## 6. Perfiles, Variables de Entorno y Secretos

### Perfiles de Ejecución (`SPRING_PROFILES_ACTIVE`)

| Escenario | Perfil / Flags | Comportamiento |
| :--- | :--- | :--- |
| **Desarrollo local (LocalStack)** | `local` (`API_ENABLED=true`, `WORKER_ENABLED=true`) | Corre API + Worker en un solo proceso apuntando a LocalStack (`http://localhost:4566`) con credenciales `test`/`test`. |
| **Contenedor API (AWS)** | `api` (`API_ENABLED=true`, `WORKER_ENABLED=false`) | Expone los endpoints REST `/api/v1/**` detrás del ALB. No levanta los workers de ingesta ni re-enriquecimiento. |
| **Contenedor Worker (AWS)** | `worker` (`API_ENABLED=false`, `WORKER_ENABLED=true`) | No expone endpoints de negocio; escucha `reading-imports-queue` y ejecuta `BookEnrichmentRetryWorker` (mantiene Actuator en puerto 8080 para probes). |
| **Producción (combinable con `api`/`worker`)** | `prod` (`SPRING_PROFILES_ACTIVE=prod,api`) | Activa `REQUIRE_SIGNED_AUTH=true` (rechaza headers sin firma y secretos default/cortos), elimina wildcard CORS (`*`), oculta `health` details (`never`) y restringe Actuator a `health,info`. |

### Variables de Entorno Principales

| Variable | Valor por defecto | Descripción |
| :--- | :--- | :--- |
| `SERVER_PORT` | `8080` | Puerto HTTP del servidor y Actuator. |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/mi_db` | URL JDBC de PostgreSQL. |
| `SPRING_DATASOURCE_USERNAME` | `postgres` | Usuario de PostgreSQL. |
| `SPRING_DATASOURCE_PASSWORD` | `secreto` | Contraseña de PostgreSQL (en AWS inyectar desde Secrets Manager / SSM). |
| `SPRING_DATA_REDIS_HOST` | `localhost` | Host de Redis / ElastiCache. |
| `SPRING_DATA_REDIS_PORT` | `6379` | Puerto de Redis. |
| `AWS_REGION` | `us-east-1` | Región AWS para S3 y SQS. |
| `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` | *(vacío; `test` en perfil `local`)* | En AWS deben dejarse vacías: `AwsConfig` utiliza automáticamente `DefaultCredentialsProvider` (IAM Task Role de ECS/EKS). |
| `AWS_ENDPOINT_URL` | *(solo perfil `local`: `http://localhost:4566`)* | Override de endpoint para LocalStack. |
| `AWS_S3_PATH_STYLE` | `false` (`true` en `local`) | Habilita path-style access para LocalStack. |
| `S3_IMPORTS_BUCKET` | `reading-wrapped-imports` | Bucket S3 para CSVs. |
| `S3_ASSETS_BUCKET` | `reading-wrapped-assets` | Bucket S3 para portadas subidas por la comunidad. |
| `S3_PRESIGNED_ENDPOINT` | *(vacío; `http://localhost:4566` en `local`)* | Endpoint público usado al firmar Presigned URLs. |
| `CDN_BASE_URL` | `https://reading-wrapped-assets.s3.amazonaws.com` | URL base pública (CloudFront / S3) para portadas. |
| `SQS_MAIN_QUEUE` / `SQS_DLQ_QUEUE` | `reading-imports-queue` / `reading-imports-dlq` | Nombres de la cola principal y DLQ. |
| `OPENLIBRARY_BASE_URL` | `https://openlibrary.org` | URL base de la API de OpenLibrary (o WireMock en QA). |
| `ENRICHMENT_RETRY_DELAY_MS` / `ENRICHMENT_RETRY_BATCH_SIZE` | `60000` / `25` | Frecuencia y tamaño de lote de `BookEnrichmentRetryWorker`. |
| `PUBLIC_SHARE_BASE_URL` | `http://localhost:5173` | URL base del frontend para enlaces compartidos (`/share/{token}`). |
| `JWT_SECRET` | `reading-wrapped-default-hmac-sha256-secret-key-2026` | Clave HMAC-SHA256 propia para firmar/verificar sesiones y JWTs en `UserContextResolver`. **Con `REQUIRE_SIGNED_AUTH=true` / perfil `prod`, falla el arranque si no se reemplaza por un secreto propio de >= 32 bytes.** |
| `GUEST_JWT_TTL_SECONDS` | `2592000` (30 días) | TTL de los JWT emitidos por `/api/v1/auth/guest-session`. |
| `REQUIRE_SIGNED_AUTH` | `false` (`true` en `prod`) | Rechaza `X-User-Id` sin firma y peticiones sin token (excepto `/auth/guest-session` y `/wrapped/shared/{token}`). |
| `OAUTH2_ISSUER_URI` / `OAUTH2_JWK_SET_URI` / `OAUTH2_AUDIENCE` | *(vacío — deshabilitado)* | Habilita verificación de JWT OAuth2/OIDC (`RS256`/`RS384`/`RS512`) vía JWKS (AWS Cognito, Google, Auth0 o Keycloak). |
| `CORS_ALLOWED_ORIGINS` | `*` *(vacío en `prod`)* | Lista separada por comas de orígenes permitidos en `/api/**`. |
| `MANAGEMENT_SERVER_PORT` | `${SERVER_PORT:8080}` | Puerto separado opcional para aislar Actuator del tráfico público del ALB. |
| `ACTUATOR_EXPOSURE_INCLUDE` / `ACTUATOR_HEALTH_SHOW_DETAILS` | `health,info,metrics,circuitbreakers,circuitbreakerevents` / `always` (`health,info` / `never` en `prod`) | Control de endpoints y nivel de detalle expuestos por Spring Boot Actuator. |
| `API_ENABLED` / `WORKER_ENABLED` | `true` / `true` | Feature toggles de rol del contenedor. |

---

## 7. Ejecución, Tests y Docker

### Ejecutar en local (con PostgreSQL, Redis y LocalStack corriendo)
```bash
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

### Ejecutar suite de tests
```bash
mvn test
```
Actualmente cubre:
* `CoreDomainTests`: limpieza/conversión ISBN y `SYNTH-*`, máquina de estados `ImportJobStatus` y `BookEnrichmentStatus`, parsers Goodreads/StoryGraph, reglas de arquetipos, resolución y emisión de sesiones firmadas/JWT, contrato JSON de `ImportJobDto`, worker de re-enriquecimiento, extracción de sinopsis de OpenLibrary, ownership de jobs y diferimiento `afterCommit`.
* `ResilienceAndWebContractTests`: orden de aspectos Resilience4j (`CircuitBreaker` + `Retry` + `RateLimiter` ante `503`/`429`/`404`) y respuestas RFC 7807 en `ImportController` + `GlobalExceptionHandler`.

### Build y ejecución con Docker (Multi-stage JRE 21)
```bash
docker build -t reading-wrapped-backend .

# Ejecutar como API
docker run -p 8080:8080 -e SPRING_PROFILES_ACTIVE=api reading-wrapped-backend

# Ejecutar como Worker
docker run -p 8081:8080 -e SPRING_PROFILES_ACTIVE=worker reading-wrapped-backend
```

---

## 8. Pendientes Conocidos (Roadmap Técnico)

* **Infraestructura AWS (Sección 8.2):** aprovisionamiento Terraform (VPC, ALB, ECS/EKS `api` y `worker`, RDS PostgreSQL 16, ElastiCache Redis 7, S3 + CloudFront, SQS + DLQ, IAM Roles y Secrets Manager).
* **Operación SQS / Jobs / Docker:** limpieza de jobs `PENDING` abandonados, ajuste de `visibilityTimeout` para CSVs grandes, usuario non-root en `Dockerfile` y `.dockerignore`.
* **Tests de integración:** incorporar pruebas con Testcontainers (PostgreSQL + Redis reales) para validar Flyway + Hibernate `ddl-auto: validate`, upserts SQL y flujo completo de `ImportWorkerListener`.

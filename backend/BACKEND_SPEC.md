# Especificación Técnica de Backend — Reading Wrapped (Java + Spring Boot)

## 1. Stack Tecnológico y Arquitectura Base

* **Lenguaje y Runtime:** Java 21 (con **Virtual Threads** habilitados: `spring.threads.virtual.enabled=true`).
* **Framework:** Spring Boot 3.x (Monolito Modular).
* **Dependencias Principales:**
  * `Spring Web` (API REST + soporte RFC 7807 `ProblemDetail`)
  * `Spring Data JPA` + `PostgreSQL Driver`
  * `Spring Data Redis` (Caché distribuida y Locks de idempotencia)
  * `Spring Cloud AWS` (S3 Presigned URLs, S3 Streaming y `@SqsListener`)
  * `Resilience4j` (Rate Limiter, Retry con Exponential Backoff + Jitter, Circuit Breaker)
  * `Flyway` (`flyway-database-postgresql` para versionado de esquema)
  * `Apache Commons CSV` (Parseo en streaming sin cargar archivos en RAM)
  * `Spring Boot Actuator` (Probes `/actuator/health/liveness` y `/actuator/health/readiness`)

### 1.1 Estructura de Paquetes (Monolito Modular)
El proyecto se empaqueta en un único `.jar` capaz de ejecutarse bajo dos perfiles o roles (`api` y `worker`):

```text
backend/
├── src/
│   ├── main/
│   │   ├── java/com/lectometro/readingwrapped/
│   │   │   ├── ingestion/       # Controlador Presigned URL, listener S3/SQS y parsers CSV (Strategy)
│   │   │   ├── catalog/         # Cliente HTTP OpenLibrary (Resilience4j), alta manual, caché Redis y entidad Book
│   │   │   ├── analytics/       # Cálculo de rachas, arquetipos lectores y generación del JSONB del Wrapped
│   │   │   └── shared/          # Configuración AWS (S3, SQS), Redis, ProblemDetail error handler y seguridad/sesión
│   │   └── resources/
│   │       ├── application.yml
│   │       └── db/migration/    # Scripts Flyway (V1__initial_schema.sql)
│   └── test/
│       └── java/com/lectometro/readingwrapped/
├── Dockerfile
└── pom.xml
```

---

## 2. Patrones de Arquitectura y Flujo de Datos

1. **Claim Check Pattern + Presigned URLs (Subida directa a S3):**
   * El backend **nunca recibe el archivo CSV ni las imágenes de portada en memoria**.
   * Emite una *Presigned URL* hacia Amazon S3 con validez de 5 minutos (`300s`).
   * **Convención estricta de `s3Key` para CSVs:** `uploads/{userId}/{jobId}.csv`. Así, cuando S3 dispara el evento `s3:ObjectCreated` a SQS, el `@SqsListener` extrae `userId` y `jobId` haciendo `.split("/")` sobre la ruta sin consultas adicionales.
2. **Competing Consumers + Dead Letter Queue (SQS + DLQ):**
   * Cola principal: `reading-imports-queue` (`visibility_timeout_seconds = 60`).
   * Cola de mensajes muertos (DLQ): `reading-imports-dlq` con `maxReceiveCount = 3` para aislar lotes o eventos corruptos.
3. **CQRS Ligero:**
   * El worker pre-calcula el resultado anual al finalizar la importación y lo persiste como `JSONB` en `wrapped_snapshots` y en Redis (`wrapped:{userId}:{year}`).
   * La lectura del dashboard responde en `< 2ms` sin ejecutar consultas `GROUP BY` en vivo.
4. **Patrón Strategy para Múltiples Formatos CSV:**
   * Interfaz `CsvFormatParser` en el paquete `ingestion` con dos implementaciones:
     * `GoodreadsCsvParser` (lee `Exclusive Shelf = read`, fechas `YYYY/MM/DD`, limpia ISBN con formato `="978..."`).
     * `StoryGraphCsvParser` (lee `Read Status = read`, fechas `YYYY-MM-DD`).
   * El worker selecciona la implementación inspeccionando la cabecera de la primera línea del stream.

---

## 3. Especificación de Contratos de API REST (`/api/v1`)

Todas las rutas expuestas por el perfil `api` utilizan el prefijo `/api/v1` y devuelven errores bajo el estándar **RFC 7807 (`ProblemDetail`)**.
* **Identificación de Usuario (`X-User-Id` / JWT):** Acepta sesiones anónimas firmadas (Guest UUID / JWT) o OAuth2 para evitar fricción de registro en el MVP.

### 3.1 `POST /api/v1/imports/presigned-url`
Valida la idempotencia en vuelo, registra el trabajo de importación y emite una URL prefirmada de S3 para subida directa (`PUT`).

* **Request Headers:** `X-User-Id: <UUID>` (o `Authorization: Bearer <token>`)
* **Request Body:**
```json
{
  "fileName": "goodreads_library_export.csv",
  "fileSha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
  "fileSizeBytes": 145820,
  "sourceFormat": "GOODREADS"
}
```
* **Validaciones de Entrada:**
  * `fileSizeBytes <= 5242880` (5 MB).
  * `fileSha256` debe coincidir con `^[a-fA-F0-9]{64}$`.
* **Respuestas:**
  * `201 Created`:
```json
{
  "jobId": "f47ac10b-58cc-4372-a567-0e02b2c3d479",
  "uploadUrl": "https://reading-wrapped-imports.s3.us-east-1.amazonaws.com/uploads/u123/f47ac10b.csv?X-Amz-Algorithm=...",
  "s3Key": "uploads/u123/f47ac10b.csv",
  "expiresInSeconds": 300,
  "status": "PENDING"
}
```
  * `409 Conflict`: Si el lock `import:lock:{userId}:{fileSha256}` ya está activo en Redis, devuelve el `jobId` en curso para evitar reprocesamiento.

### 3.2 `GET /api/v1/imports/{jobId}/status`
Consulta el progreso del procesamiento asíncrono.

* **Response (`200 OK`):**
```json
{
  "jobId": "f47ac10b-58cc-4372-a567-0e02b2c3d479",
  "status": "PARTIAL_SUCCESS",
  "totalRows": 412,
  "processedRows": 410,
  "failedRows": 2,
  "progressPercentage": 100,
  "errors": [
    {
      "rowNumber": 84,
      "rawIdentifier": "ISBN-CORRUPTO-99",
      "reason": "Formato de fecha de lectura inválido: '2026/99/99'"
    }
  ],
  "createdAt": "2026-11-14T22:10:00Z",
  "completedAt": "2026-11-14T22:10:18Z"
}
```

### 3.3 `GET /api/v1/wrapped/{year}` y `GET /api/v1/wrapped/shared/{shareToken}`
Devuelve el snapshot anual pre-calculado desde Redis (`wrapped:{userId}:{year}`) o desde `wrapped_snapshots.metrics_payload` en PostgreSQL si expiró el TTL.

* **Response (`200 OK`):**
```json
{
  "userId": "a1b2c3d4-e5f6-7890-1234-56789abcdef0",
  "year": 2026,
  "shareToken": "rw_2026_9f8e7d6c5b4a",
  "summary": {
    "totalBooks": 42,
    "totalPages": 14850,
    "averagePagesPerDay": 40.6,
    "averageRatingGiven": 4.15,
    "longestBook": {
      "title": "El camino de los reyes",
      "author": "Brandon Sanderson",
      "pages": 1200,
      "coverUrl": "https://covers.openlibrary.org/b/isbn/9788466657662-L.jpg"
    },
    "shortestBook": {
      "title": "La metamorfosis",
      "author": "Franz Kafka",
      "pages": 96,
      "coverUrl": "https://covers.openlibrary.org/b/isbn/9788420651361-L.jpg"
    }
  },
  "seasonality": {
    "topMonth": "JULY",
    "booksPerMonth": [3, 2, 4, 3, 5, 4, 7, 3, 2, 3, 4, 2],
    "longestStreakMonths": 12
  },
  "preferences": {
    "topGenres": [
      { "genre": "Science Fiction", "count": 16, "percentage": 38.1 },
      { "genre": "Fantasy", "count": 12, "percentage": 28.5 },
      { "genre": "Non-Fiction", "count": 8, "percentage": 19.0 }
    ],
    "topAuthors": [
      { "author": "Isaac Asimov", "booksRead": 5, "totalPages": 1620 },
      { "author": "Ursula K. Le Guin", "booksRead": 4, "totalPages": 1150 }
    ]
  },
  "archetype": {
    "code": "SCI_FI_MARATHONER",
    "title": "Explorador Intergaláctico de Tochos",
    "description": "Leíste más de 350 páginas promedio por libro con un dominio absoluto de la Ciencia Ficción."
  }
}
```

### 3.4 `POST /api/v1/wrapped/{year}/share`
Genera o recupera el token público de solo lectura para compartir el Wrapped de ese año.
* **Response (`200 OK`):** `{ "shareUrl": "https://.../share/rw_2026_9f8e7d6c5b4a", "shareToken": "rw_2026_9f8e7d6c5b4a" }`

### 3.5 Endpoints del Catálogo Comunitario
1. **`GET /api/v1/catalog/books/search?q={query}`**
   * Busca en PostgreSQL/Redis por título o autor (usando índice `idx_books_title_author`) antes de crear un libro manual.
2. **`POST /api/v1/catalog/books/cover-upload-url`**
   * Genera una Presigned URL hacia S3 (`covers/{bookId}.webp`) restringida a imágenes.
   * **Validaciones:** `contentType` en `["image/webp", "image/jpeg", "image/png"]`, `fileSizeBytes <= 1048576` (1 MB).
   * **Response (`201 Created`):**
```json
{
  "uploadUrl": "https://reading-wrapped-assets.s3.us-east-1.amazonaws.com/covers/c9a8b7.webp?X-Amz-...",
  "publicCoverUrl": "https://d111111abcdef8.cloudfront.net/covers/c9a8b7.webp",
  "expiresInSeconds": 300
}
```
3. **`POST /api/v1/catalog/books`**
   * Registra un libro en el catálogo global (`source = 'COMMUNITY'`), actualiza Redis y opcionalmente registra la lectura.
   * **Request Body:**
```json
{
  "isbn": "9789878433127",
  "title": "Nuestra parte de noche",
  "author": "Mariana Enriquez",
  "description": "Un padre y un hijo atraviesan la Argentina en plena dictadura...",
  "pageCount": 672,
  "publishYear": 2019,
  "genres": ["Horror", "Fiction"],
  "coverUrl": "https://d111111abcdef8.cloudfront.net/covers/c9a8b7.webp",
  "markAsRead": {
    "enabled": true,
    "dateRead": "2026-08-15",
    "userRating": 5
  }
}
```
   * **Comportamiento Transaccional (`@Transactional`):**
     1. Si no tiene ISBN, genera un ISBN sintético determinístico: `SYNTH-` + primeros 14 chars hex de `SHA256(normalize(title) + "|" + normalize(author))`.
     2. Inserta en `books` con `ON CONFLICT (isbn13) DO UPDATE` usando `COALESCE` para completar solo campos vacíos sin pisar portadas o descripciones existentes.
     3. Escribe en Redis bajo `book:isbn:{isbn13}` (TTL 30 días).
     4. Si `markAsRead.enabled == true`, hace Upsert en `user_reads` y dispara (`@Async`) el recálculo de `wrapped_snapshots`, invalidando `wrapped:{userId}:{year}` en Redis.

---

## 4. Máquina de Estados y Algoritmo del Worker (`@SqsListener`)

### 4.1 Máquina de Estados (`ImportJobStatus`) y Guardas de Transición
```text
[ PENDING ] ---> (S3 dispara evento a SQS y Worker toma el mensaje)
     |
     v
[ PROCESSING ]
     |
     +---> (processed_rows > 0 AND failed_rows == 0) ---------> [ COMPLETED ]
     |
     +---> (processed_rows > 0 AND failed_rows > 0) ----------> [ PARTIAL_SUCCESS ]
     |
     +---> (Excepción fatal de formato o 100% filas fallidas) -> [ FAILED ]
```

Para garantizar consistencia frente a entregas duplicadas o fuera de orden en SQS (*at-least-once delivery*), se implementa una **Máquina de Estados Ligera en el Dominio (Rich Enum)** combinada con **transiciones atómicas en SQL** (sin usar frameworks pesados como *Spring Statemachine*):

```java
public enum ImportJobStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    PARTIAL_SUCCESS,
    FAILED;

    public boolean canTransitionTo(ImportJobStatus next) {
        return switch (this) {
            case PENDING -> next == PROCESSING || next == FAILED;
            case PROCESSING -> next == COMPLETED || next == PARTIAL_SUCCESS || next == FAILED;
            case COMPLETED, PARTIAL_SUCCESS, FAILED -> false; // Estados terminales
        };
    }

    public static ImportJobStatus resolveFinalStatus(int processedRows, int failedRows) {
        if (processedRows == 0 && failedRows > 0) return FAILED;
        if (processedRows > 0 && failedRows > 0) return PARTIAL_SUCCESS;
        return COMPLETED;
    }
}
```
* **Guarda Optimista en PostgreSQL:** Cada cambio de estado valida el estado origen (`UPDATE import_jobs SET status = :nextStatus WHERE id = :jobId AND status = :expectedCurrentStatus`).
* **Máquina de Estados de Enriquecimiento de Libros (`BookEnrichmentStatus`):** Controla el ciclo de vida de metadatos externos (`ENRICHED`, `PENDING_RETRY` cuando OpenLibrary falla temporalmente con `503`/`429`, y `NOT_APPLICABLE` cuando es un ISBN sintético `SYNTH-*` o `404` definitivo, evitando reintentos infinitos).

### 4.2 Algoritmo Paso a Paso del Worker
1. **Recepción del Evento:** Recibe `S3EventNotification` desde `reading-imports-queue` y extrae `userId` y `jobId` del `s3Key` (`uploads/{userId}/{jobId}.csv`).
2. **Adquisición de Lock:** Ejecuta `redisTemplate.opsForValue().setIfAbsent("import:lock:" + userId + ":" + sha256, jobId, Duration.ofMinutes(10))`. Si devuelve `false`, confirma (`ACK`) el mensaje y termina sin reprocesar.
3. **Descarga por Streaming:** Abre un `ResponseInputStream<GetObjectResponse>` directamente desde S3 hacia `CSVParser` de Apache Commons CSV. **Prohibido usar `readAllBytes()` o `readAllLines()`**.
4. **Filtro de Lecturas:** Solo procesa filas cuyo estado sea `read` (`Exclusive Shelf` en Goodreads / `Read Status` en StoryGraph) y posean fecha de lectura válida.
5. **Limpieza y Resolución de ISBN:**
   * Limpia caracteres de exportación de Goodreads (`="9780441172719"` -> `replaceAll("[^0-9X]", "")`). Si es ISBN-10, lo convierte a ISBN-13.
   * Si la fila no trae ISBN, genera el identificador sintético determinístico `SYNTH-{14_chars_sha256}`.
6. **Cache-Aside + Enriquecimiento con OpenLibrary:**
   * Consulta primero Redis (`book:isbn:{isbn13}`) y luego la tabla `books` de PostgreSQL.
   * En caso de *Cache Miss*, invoca la API de OpenLibrary protegida con `Resilience4j`.
   * Si el *Circuit Breaker* está abierto o la API falla tras los reintentos, aplica **Fallback**: guarda el libro con los metadatos del CSV (`source = 'CSV_FALLBACK'`, `needs_enrichment = true`).
7. **Persistencia Idempotente y Pre-cálculo:**
   * Realiza `INSERT ... ON CONFLICT (user_id, book_id, date_read) DO UPDATE` en `user_reads`.
   * Calcula el snapshot anual (`AnalyticsService`), hace Upsert en `wrapped_snapshots` y calienta la caché en Redis (`wrapped:{userId}:{year}`).

---

## 5. Configuración de Resiliencia (`application.yml`)

```yaml
spring:
  threads:
    virtual:
      enabled: true # Habilita Virtual Threads en Java 21 para I/O bloqueante

resilience4j:
  ratelimiter:
    instances:
      openLibraryApi:
        limitForPeriod: 5
        limitRefreshPeriod: 1s
        timeoutDuration: 3s
  retry:
    instances:
      openLibraryApi:
        maxAttempts: 3
        waitDuration: 1s
        enableExponentialBackoff: true
        exponentialBackoffMultiplier: 2
        enableRandomizedWait: true
        randomizedWaitFactor: 0.5
        retryExceptions:
          - org.springframework.web.client.HttpServerErrorException
          - org.springframework.web.client.ResourceAccessException
  circuitbreaker:
    instances:
      openLibraryApi:
        slidingWindowType: COUNT_BASED
        slidingWindowSize: 20
        minimumNumberOfCalls: 10
        failureRateThreshold: 50
        waitDurationInOpenState: 30s
        permittedNumberOfCallsInHalfOpenState: 3
```

---

## 6. Reglas Determinísticas del Arquetipo Lector (`AnalyticsService`)

Se evalúan en estricto orden de prioridad al finalizar el procesamiento del año:

| Orden | Código | Condición Lógica | Título Asignado |
| :--- | :--- | :--- | :--- |
| 1 | `TOME_DEVOURER` | `totalPages / totalBooks >= 500` y `totalBooks >= 10` | Devorador de Tochos Épicos |
| 2 | `SPRINTER_READER` | `totalBooks >= 50` y `totalPages / totalBooks < 280` | Velocista Literario |
| 3 | `GENRE_SPECIALIST` | `topGenre.percentage >= 60.0` | Maestro Absoluto de `{topGenre.name}` |
| 4 | `AUTHOR_LOYALIST` | `topAuthor.booksRead >= 5` | Fan Incondicional de `{topAuthor.name}` |
| 5 | `HARSH_CRITIC` | `averageRatingGiven <= 2.8` | Crítico Implacable |
| 6 | `ECLECTIC_EXPLORER` | *(Default si no cumple las anteriores)* | Explorador Ecléctico |

---

## 7. Modelo de Datos Relacional (PostgreSQL + Flyway) y Redis

### 7.1 Esquema SQL Consolidado (`src/main/resources/db/migration/V1__initial_schema.sql`)

```sql
-- 1. Control de estado y trazabilidad de cada subida CSV
CREATE TABLE import_jobs (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    file_sha256 VARCHAR(64) NOT NULL,
    s3_key VARCHAR(255) NOT NULL,
    status VARCHAR(30) NOT NULL, -- PENDING | PROCESSING | COMPLETED | PARTIAL_SUCCESS | FAILED
    total_rows INT DEFAULT 0,
    processed_rows INT DEFAULT 0,
    failed_rows INT DEFAULT 0,
    error_details JSONB,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMP
);

CREATE INDEX idx_import_jobs_user_id ON import_jobs (user_id);

-- 2. Catálogo global compartido entre todos los usuarios
CREATE TABLE books (
    id UUID PRIMARY KEY,
    isbn13 VARCHAR(20) NOT NULL UNIQUE, -- ISBN-13 limpio o SYNTH-{14_chars_sha256}
    title VARCHAR(500) NOT NULL,
    author VARCHAR(500) NOT NULL,
    description TEXT,
    page_count INT,
    genres TEXT[],
    cover_url VARCHAR(1000),
    publish_year INT,
    needs_enrichment BOOLEAN NOT NULL DEFAULT FALSE,
    source VARCHAR(20) NOT NULL DEFAULT 'OPEN_LIBRARY', -- 'OPEN_LIBRARY' | 'COMMUNITY' | 'CSV_FALLBACK'
    created_by_user_id UUID,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_books_needs_enrichment ON books (needs_enrichment) WHERE needs_enrichment = TRUE;
CREATE INDEX idx_books_title_author ON books (LOWER(title), LOWER(author));

-- 3. Historial de lectura con Idempotencia Dura
CREATE TABLE user_reads (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    book_id UUID NOT NULL REFERENCES books(id),
    date_read DATE NOT NULL,
    user_rating INT CHECK (user_rating BETWEEN 1 AND 5),
    pages_read INT,
    CONSTRAINT uk_user_book_date UNIQUE (user_id, book_id, date_read)
);

CREATE INDEX idx_user_reads_user_date ON user_reads (user_id, date_read);

-- 4. Vista pre-calculada lista para lectura rápida (CQRS)
CREATE TABLE wrapped_snapshots (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    year INT NOT NULL,
    share_token VARCHAR(64) UNIQUE NOT NULL,
    metrics_payload JSONB NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_user_year UNIQUE (user_id, year)
);
```

### 7.2 Estructura de Claves en Redis
* `book:isbn:{isbn13}` (TTL: **30 días**) — JSON con portada, descripción y géneros del libro.
* `import:lock:{userId}:{fileSha256}` (TTL: **10 minutos**) — Lock distribuido (`SETNX`) para evitar procesamiento concurrente del mismo CSV.
* `wrapped:{userId}:{year}` (TTL: **24 horas**) — Caché directa del payload `JSONB` del Wrapped anual.

---

## 8. Contenedorización e Infraestructura (Docker + AWS)

### 8.1 `Dockerfile` Multi-Stage Optimizado
```dockerfile
# --- ETAPA 1: Compilar la aplicación ---
FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn clean package -DskipTests

# --- ETAPA 2: Runtime ligero con JRE ---
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=builder /app/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
```

### 8.2 Topología Cloud (AWS + Terraform)
* **Red (VPC):**
  * **Subnet Pública:** Application Load Balancer (ALB, puerto 443) + NAT Gateway.
  * **Subnet Privada de Cómputo:** Contenedores Spring Boot (`api` y `worker` en ECS Fargate / EKS), aceptando tráfico en puerto 8080 únicamente desde el Security Group del ALB.
  * **Subnet de Datos:** PostgreSQL 16 (RDS, puerto 5432 sólo desde SG de la app) y Redis 7 (ElastiCache, puerto 6379).
* **Permisos sin credenciales en código (IAM Roles):** El contenedor posee rol IAM con permisos `s3:GetObject`, `s3:PutObject` y `sqs:ReceiveMessage` / `sqs:DeleteMessage`.

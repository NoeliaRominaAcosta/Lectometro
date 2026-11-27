# Reading Wrapped (Lectómetro) — Plataforma Data-Intensive & Event-Driven

**Reading Wrapped (Lectómetro)** es una plataforma orientada a eventos donde los usuarios importan su historial de lectura (`.csv` de Goodreads o The StoryGraph) o registran libros manualmente en el catálogo comunitario, y el sistema procesa estadísticas anuales complejas, rachas, arquetipos lectores y tarjetas visuales interactivas tipo "Stories" listas para compartir.

---

## 1. ¿Cómo funcionan los Streams en este proyecto?

El concepto de **Streaming** es la pieza central para cumplir con el **DoD 1 (Prueba de Memoria Constante: procesar 1.000+ libros con el contenedor limitado a `-Xmx256m` de RAM sin sufrir `OutOfMemoryError`)**.

El flujo evita en todo momento que el archivo CSV completo exista en la memoria RAM del backend, combinando dos técnicas: **Claim Check Pattern** en la subida y **Network-to-Parser I/O Streaming** en el Worker.

### 1.1 En la Subida: El archivo nunca toca el Backend (Claim Check Pattern)
En una aplicación tradicional, el cliente envía un `multipart/form-data` al backend y Spring Boot carga los megabytes del archivo en el Heap de Java. Aquí:
1. El frontend (`frontend/src/components/uploader/CsvDropzone.tsx`) pide permiso a `ImportController.java` enviando solo metadatos ligeros (`fileName`, `fileSha256`, `fileSizeBytes`).
2. El backend devuelve una **Presigned URL** de S3 y el navegador hace un `PUT` binario directo hacia Amazon S3 (`frontend/src/api/wrappedClient.ts`). **Consumo de RAM en Java durante la subida: ~0 KB.**

### 1.2 En el Worker: Tubería de Streaming directo desde S3 (`ResponseInputStream` $\rightarrow$ `CSVParser`)
Cuando el archivo termina de subirse, S3 envía un evento ligero a la cola SQS (`reading-imports-queue`). El consumidor `ImportWorkerListener.java` procesa el archivo conectando tres streams en cadena dentro de un bloque `try-with-resources`:

```java
// ImportWorkerListener.java
try (ResponseInputStream<GetObjectResponse> s3Stream = s3Client.getObject(getReq);
     Reader reader = new InputStreamReader(s3Stream, StandardCharsets.UTF_8);
     CSVParser csvParser = CSVFormat.DEFAULT.builder()
             .setHeader()
             .setSkipHeaderRecord(true)
             .setIgnoreEmptyLines(true)
             .setTrim(true)
             .build()
             .parse(reader)) {

    for (CSVRecord csvRecord : csvParser) {
        // Se procesa 1 sola fila a la vez
    }
}
```

#### ¿Cómo viajan los bytes paso a paso?
1. **`ResponseInputStream<GetObjectResponse>` (AWS SDK v2):**
   * `s3Client.getObject(getReq)` **no descarga el archivo entero**. Abre un socket TCP/HTTP contra S3 y mantiene un buffer de red pequeño (unos pocos kilobytes).
   * Está explícitamente prohibido llamar a `.readAllBytes()` o `Files.readAllLines()`.
2. **`InputStreamReader` (Decodificador al vuelo):**
   * Envuelve el stream de bytes de S3 y los traduce a caracteres `UTF-8` a medida que el parser los solicita.
3. **`CSVParser` de Apache Commons CSV (Iterador perezoso / Lazy Iterator):**
   * `CSVParser` implementa `Iterable<CSVRecord>`. Al principio solo lee la primera línea del stream para extraer las cabeceras (`Book Id`, `Exclusive Shelf`, `Read Status`, etc.) y elegir la estrategia (`GoodreadsCsvParser.java` o `StoryGraphCsvParser.java`).
   * En cada vuelta del `for (CSVRecord csvRecord : csvParser)`, el iterador pide al `InputStreamReader` **únicamente los bytes hasta el siguiente salto de línea (`\n`)**, construye un objeto `CSVRecord` en memoria y entra al cuerpo del bucle.
4. **Persistencia inmediata y recolección de basura (GC):**
   * Dentro del bucle, esa única fila se transforma en un `ParsedBookRow`, se enriquece vía Redis/OpenLibrary (`CatalogService.java`) y se guarda inmediatamente en PostgreSQL con `JdbcTemplate` (`INSERT INTO user_reads ... ON CONFLICT DO UPDATE`).
   * Como usamos `JdbcTemplate` directo en vez de acumular miles de entidades gestionadas en el `PersistenceContext` (caché de primer nivel) de Hibernate/JPA, al terminar la vuelta del bucle tanto el `CSVRecord` como el `ParsedBookRow` quedan sin referencias y el Garbage Collector de Java los libera de inmediato.

### 1.3 Virtual Threads (Java 21) + I/O Bloqueante Eficiente
El streaming desde S3, las llamadas HTTP a OpenLibrary y los `INSERT` en PostgreSQL son operaciones de **I/O bloqueante**.
* Al tener habilitado `spring.threads.virtual.enabled: true` en `application.yml`, cada vez que el `s3Stream` espera nuevos bytes por red o espera respuesta de Redis/OpenLibrary, la JVM desmonta el *Virtual Thread* del hilo del sistema operativo sin bloquear CPU ni consumir el stack de ~1 MB de un hilo tradicional.

### Resumen del impacto en memoria
$$\text{Complejidad Espacial en RAM} = \mathcal{O}(1) \text{ respecto al total de filas del CSV}$$

Ya sea que el usuario suba un CSV con **25 libros** o uno con **50.000 libros**, en la memoria RAM del contenedor Java solo vive **1 fila activa a la vez**, manteniendo el Heap plano muy por debajo del límite de `256 MB` que verifica `qa-harness/tests/test_01_constant_memory.py`.

---

## 2. ¿Qué es un Worker y cómo se usa acá?

### 2.1 ¿Qué es un Worker en arquitectura de software?
En una aplicación web tradicional (síncrona), cuando un usuario hace una petición HTTP, el servidor web (la **API**) recibe el pedido, hace todo el trabajo pesado y recién ahí le responde al navegador.
* **El problema:** Si el usuario sube un CSV con 500 libros y hay que consultar una API externa (OpenLibrary) que nos limita a pocas peticiones por segundo, procesar todo el archivo puede tardar entre 20 segundos y 2 minutos. Si haces eso dentro de la petición HTTP del navegador, ocurre un **HTTP Timeout (`504 Gateway Timeout`)**, la pantalla del usuario se queda congelada y, si entran 100 usuarios al mismo tiempo, saturan todos los hilos de tu servidor web.

Un **Worker (Trabajador en segundo plano)** es un proceso o componente **desacoplado del tráfico HTTP del usuario** cuya única misión es **escuchar una cola de mensajes (como Amazon SQS)** y ejecutar tareas pesadas, lentas o asíncronas a su propio ritmo.

* **La API Web (`api`):** Atiende al usuario en menos de `50 ms` (*"Recibí tu pedido, tu número de trámite es `jobId`, consúltame en unos segundos cómo va"*).
* **La Cola (`SQS`):** Actúa como amortiguador (*buffer*). Si a fin de año 10.000 personas suben su CSV en el mismo minuto, los 10.000 eventos esperan ordenados en la cola sin tirar ningún servidor.
* **El Worker (`worker`):** Va tomando mensajes de la cola uno por uno (o de a pocos en paralelo), hace el trabajo pesado (parsear el CSV, llamar a OpenLibrary con reintentos, calcular estadísticas) y actualiza la base de datos.

---

### 2.2 ¿Cómo se usa y está implementado el Worker en este proyecto?

En **Lectómetro**, en lugar de crear dos repositorios separados, usamos el patrón de **Monolito Modular**: un único proyecto Spring Boot (`backend/`) donde el Worker vive en la clase `ImportWorkerListener.java` y se puede encender o apagar mediante la propiedad `app.worker.enabled` en `application.yml`.

#### El ciclo de vida completo del Worker en Lectómetro:

```mermaid
sequenceDiagram
    participant UI as Frontend React
    participant S3 as Amazon S3 (Bucket)
    participant SQS as Cola SQS Principal
    participant DLQ as Cola DLQ (Muertos)
    participant WK as Worker (@SqsListener)
    participant RD as Redis + Postgres

    UI->>S3: 1. Sube archivo uploads/{userId}/{jobId}.csv
    S3->>SQS: 2. Dispara evento automático s3:ObjectCreated
    SQS->>WK: 3. Entrega mensaje JSON a onS3ImportEvent()
    alt Mensaje corrupto / Poison Pill
        WK-->>SQS: Lanza excepción (Falla 3 veces)
        SQS->>DLQ: Mueve mensaje a reading-imports-dlq
    else Mensaje válido
        WK->>RD: 4. Adquiere Lock Redis + Cambia job a PROCESSING
        WK->>S3: 5. Abre Stream del CSV línea por línea
        loop Por cada fila leída ("read")
            WK->>RD: 6. Enriquecimiento (Redis -> DB -> OpenLibrary / Fallback)
            WK->>RD: 7. Upsert idempotente en user_reads
        end
        WK->>RD: 8. Calcula Wrapped anual (JSONB) y marca COMPLETED
        WK-->>SQS: 9. Confirma mensaje (ACK -> se borra de la cola)
    end
```

#### Las 6 responsabilidades exactas de nuestro Worker (`ImportWorkerListener.java`):

1. **Escucha reactiva con `@SqsListener`:**
   * Gracias a `Spring Cloud AWS`, la anotación `@SqsListener("reading-imports-queue")` hace que Spring Boot mantenga un *long-polling* eficiente contra SQS. Apenas un CSV cae en S3, S3 avisa a SQS (configurado en `infra/localstack/init-aws.sh`) y el método `onS3ImportEvent(String rawMessage)` se dispara automáticamente.

2. **Extracción sin consultas extra y Filtro de *Poison Pills*:**
   * El evento de S3 solo trae el nombre del archivo (`s3Key`). Como al crear la Presigned URL obligamos a que la ruta sea `uploads/{userId}/{jobId}.csv`, el Worker hace `s3Key.split("/")` y ya sabe de qué usuario y de qué trabajo se trata.
   * Si alguien inyecta un mensaje basura en la cola (lo que prueba `qa-harness/tests/test_04_dlq_poison_pill.py`), el Worker lanza una excepción. SQS lo reintenta 3 veces (`maxReceiveCount = 3`) y, al ver que sigue fallando, lo aísla automáticamente en la **Dead Letter Queue (`reading-imports-dlq`)** para que no trabe al resto de los usuarios.

3. **Idempotencia frente a mensajes duplicados:**
   * SQS garantiza entrega *at-least-once* (al menos una vez), lo que significa que a veces puede entregar el mismo mensaje dos veces a dos instancias distintas del Worker.
   * Antes de tocar el CSV, el Worker toma un **Lock distribuido en Redis** (`SETNX` sobre `import:worker:exec:{userId}:{sha256}`) y hace una transición atómica en PostgreSQL (`UPDATE import_jobs SET status = 'PROCESSING' WHERE id = ? AND status = 'PENDING'`). Si otro Worker ya lo tomó, descarta el mensaje duplicado en 1 milisegundo.

4. **Enriquecimiento resiliente y Tolerancia a Fallos Parciales:**
   * Lee el CSV en streaming fila por fila.
   * Por cada libro llama a `CatalogService.java` (que busca en Redis $\rightarrow$ PostgreSQL $\rightarrow$ OpenLibrary con **Circuit Breaker**).
   * Si la fila 84 tiene una fecha rota (`2026/99/99`), el Worker captura `CsvRowParseException`, anota el error de la fila 84 en `rowErrors` y **sigue con la fila 85**. Así el usuario obtiene un `PARTIAL_SUCCESS` en vez de perder toda su importación por culpa de un solo libro mal cargado.

5. **Actualización de progreso para la barra de la UI:**
   * Cada 25 filas procesadas, el Worker actualiza `total_rows`, `processed_rows` y `failed_rows` en la tabla `import_jobs`. Cuando el componente `ProgressBar.tsx` del frontend consulta `GET /api/v1/imports/{jobId}/status` cada 2 segundos, ve cómo avanza el porcentaje en vivo.

6. **Pre-cálculo CQRS al finalizar:**
   * Antes de marcar el trabajo como `COMPLETED`, el Worker llama a `AnalyticsService.java`, calcula todo el JSON del Wrapped anual (páginas, rachas, géneros, arquetipo lector) y lo deja guardado tanto en PostgreSQL (`wrapped_snapshots`) como en Redis (`wrapped:{userId}:{year}`).
   * Gracias a que el Worker hizo este cálculo al final de la importación, cuando el usuario entra a ver sus Stories (`GET /api/v1/wrapped/2026`), la API responde en **menos de 2 milisegundos** leyendo directo de Redis.

---

## 3. ¿Qué es el QA Harness y cómo se usa en este proyecto?

### 3.1 ¿Qué es un Test Harness en ingeniería de software?

Un **Test Harness (Arnés de Pruebas)** no es un simple test unitario que prueba una función aislada en memoria. Es un **banco de pruebas automatizado externo** que se conecta a todo el sistema levantado de verdad (la aplicación Java, PostgreSQL, Redis, S3, SQS y mocks de servicios externos) para **simular escenarios del mundo real, inyectar fallos de infraestructura y verificar que la arquitectura soporte el castigo**.

Piénsalo como el **túnel de viento o el banco de pruebas de choque (*crash test*) de un auto**:
* Un **test unitario** (`JUnit` en Java) verifica que el volante gire bien en el taller.
* El **Test Harness** (`qa-harness/`) pone el auto en la pista a 200 km/h, le pincha una rueda a propósito (apaga OpenLibrary con un error `503` o mete un mensaje venenoso en SQS) y mide con sensores (`Spring Boot Actuator` y consultas directas a PostgreSQL) si el auto mantuvo la estabilidad sin estrellarse.

---

### 3.2 ¿Cómo está construido el Harness en este proyecto?

Vive en la carpeta `qa-harness/` y está escrito en **Python** (`pytest` + `httpx` + `boto3` + `psycopg` + `redis` + `rich`) para actuar como un **auditor totalmente independiente** del código Java.

Tiene 4 piezas internas que trabajan en equipo:

1. **La Fábrica de CSVs (`qa-harness/generators/csv_factory.py`):**
   * Genera en memoria archivos CSV idénticos a los de Goodreads (de 15, 25 o **1.000 libros**), calculando su hash `SHA-256` real, incluyendo un 15% de libros sin ISBN (para forzar la generación de `SYNTH-...`) y permitiendo inyectar filas corruptas a pedido.
2. **El Cliente de Usuario (`qa-harness/clients/api_client.py`):**
   * Actúa como si fuera el Frontend React: pide la Presigned URL a `POST /api/v1/imports/presigned-url`, sube el CSV por `PUT` directo a S3 y hace *polling* a `GET /api/v1/imports/{jobId}/status` hasta que el Worker termina.
3. **El Saboteador / Inspector de AWS (`qa-harness/clients/aws_inspector.py`):**
   * Usa `boto3` para conectarse directamente a SQS/S3 (en LocalStack o en AWS Stage). Permite inyectar mensajes corruptos (*Poison Pills*) directo en la cola principal y espiar la **Dead Letter Queue (`reading-imports-dlq`)** para confirmar que el mensaje defectuoso terminó ahí.
4. **El Inspector de Infraestructura (`qa-harness/clients/infra_inspector.py`):**
   * Hace auditoría de "caja blanca":
     * Consulta `/actuator/metrics/jvm.memory.used?tag=area:heap` de Spring Boot en vivo para medir cuántos megabytes de RAM está consumiendo Java mientras procesa el CSV.
     * Consulta `/actuator/circuitbreakers` para verificar si Resilience4j abrió el circuito (`OPEN`).
     * Le ordena a **WireMock** (`http://localhost:8089/__admin/mappings`) que empiece a devolver errores `HTTP 503` simulando que OpenLibrary se cayó.
     * Abre una conexión SQL directa a **PostgreSQL** para contar exactamente cuántas filas hay en `user_reads` y cuántos libros quedaron con `needs_enrichment = TRUE`.

---

### 3.3 ¿Qué valida exactamente? (Los 4 Tests del Definition of Done)

El archivo principal `qa-harness/run_harness.py` ejecuta secuencialmente las 4 pruebas que definen si el MVP está aprobado:

| Test | Archivo | Qué hace el Harness paso a paso | Qué demuestra de tu Arquitectura |
| :--- | :--- | :--- | :--- |
| **DoD 1: Memoria Constante** | `test_01_constant_memory.py` | Genera un CSV de **1.000 libros**, lo sube a S3 y, cada `0.5s` mientras el Worker lo procesa, mide el Heap de la JVM en `/actuator/metrics/jvm.memory.used`. Falla si supera los `256 MB` o si una sola fila se pierde. | Que el **Claim Check Pattern** y el **Streaming CSV** (`ResponseInputStream` $\rightarrow$ `CSVParser`) funcionan sin cargar el archivo completo en RAM. |
| **DoD 2: Idempotencia Doble** | `test_02_double_idempotency.py` | **Fase A:** Lanza 2 hilos concurrentes al mismo milisegundo subiendo el mismo CSV de 25 libros. **Fase B:** Toma ese mismo CSV, le agrega 2 libros nuevos al final (27 en total) y lo vuelve a subir. Luego hace `SELECT COUNT(*) FROM user_reads` y exige que dé **exactamente 27**. | Que el **Lock distribuido en Redis (`SETNX`)** frena peticiones duplicadas en vuelo y que el **`ON CONFLICT DO UPDATE` (Upsert)** en PostgreSQL jamás duplica lecturas históricas. |
| **DoD 3: Caída de Terceros (Circuit Breaker)** | `test_03_circuit_breaker.py` | 1. Sabotea WireMock para que OpenLibrary devuelva `503`. 2. Sube 15 libros para que Resilience4j detecte el fallo y verifica que `/actuator/circuitbreakers` diga **`OPEN`**. 3. Con el circuito abierto, sube otro CSV de 20 libros y cronometra que **termine en `< 3.0 segundos`** guardando los libros con `needs_enrichment = true`. | Que la app no se cuelga cuando una API externa muere: aplica **Fail-Fast + Degradación Elegante (Fallback)**. |
| **DoD 4: Envenenamiento de Cola (DLQ)** | `test_04_dlq_poison_pill.py` | Inyecta un evento S3 falso y corrupto (`POISON_PILL_INVALID_KEY//...`) directo en `reading-imports-queue`. Espera a que el Worker falle 3 veces y verifica que el mensaje aparezca en `reading-imports-dlq` con `ApproximateReceiveCount >= 3`. | Que un mensaje venenoso nunca bloquea la cola principal en un bucle infinito y se aísla en la **Dead Letter Queue**. |

---

## 4. Cómo levantar el proyecto y ejecutar el QA Harness

1. **Levantar la infraestructura y el backend en Docker:**
   ```bash
   docker compose up -d --build
   ```
2. **Instalar dependencias y correr el Harness Automatizado de Pruebas (4 DoD):**
   ```bash
   cd qa-harness
   pip install -r requirements.txt

   # Correr toda la suite secuencialmente en local
   python run_harness.py --env local

   # O correr un escenario puntual
   python run_harness.py --env local --only dod1_memory
   python run_harness.py --env local --only dod2_idempotency
   python run_harness.py --env local --only dod3_circuit_breaker
   python run_harness.py --env local --only dod4_dlq
   ```
3. **Levantar el Frontend PWA (React + Vite):**
   ```bash
   cd frontend
   npm install
   npm run dev
   ```

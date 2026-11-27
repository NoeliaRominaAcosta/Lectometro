# Alcances del MVP — Reading Wrapped (Lectómetro)

## 1. Visión General del Proyecto
**Reading Wrapped (Lectómetro)** es una plataforma *data-intensive* y orientada a eventos donde los usuarios importan su historial de lectura (archivos CSV de Goodreads, StoryGraph o exports de Kindle) o registran libros manualmente, y el sistema procesa estadísticas anuales complejas, rachas, arquetipos lectores y tarjetas visuales interactivas tipo "Stories" listas para compartir.

---

## 2. Módulos Funcionales del MVP (In-Scope)

### Módulo 1: Ingesta Asíncrona e Idempotente (CSV Upload)
* **Subida directa a S3 (Claim Check Pattern):** Solicitud de permiso de subida para archivos `.csv` de Goodreads o StoryGraph sin pasar el archivo por la memoria RAM del backend.
* **Validación de duplicados en vuelo:** Huella digital del archivo (`SHA-256`) calculada en el cliente para evitar reprocesar un archivo idéntico simultáneamente.
* **Trazabilidad y progreso:** Seguimiento del estado de la importación (`PENDING`, `PROCESSING`, `COMPLETED`, `PARTIAL_SUCCESS`, `FAILED`) con porcentaje de avance y detalle de filas fallidas.

### Módulo 2: Pipeline de Enriquecimiento de Datos (Background Worker)
* **Parseo en streaming del CSV:** Extracción de ISBN, título, autor, páginas, fecha de lectura y calificación soportando múltiples formatos (Goodreads y StoryGraph) mediante el patrón *Strategy*.
* **Soporte para libros sin ISBN:** Generación de un identificador sintético determinístico (`SYNTH-{hash}`) basado en título y autor normalizados cuando el CSV no incluye `ISBN13`.
* **Enriquecimiento resiliente con OpenLibrary API:** Obtención de géneros literarios, portada oficial y año de publicación original utilizando caché en Redis y protección mediante *Rate Limiter*, *Retry con Exponential Backoff + Jitter* y *Circuit Breaker*.
* **Degradación elegante (Fallback) y Fallos Parciales:**
  * Si OpenLibrary está caído, el libro se guarda con los datos básicos del CSV y se marca con `needs_enrichment = true` para completarlo posteriormente.
  * Si filas específicas están corruptas, el trabajo finaliza en `PARTIAL_SUCCESS` detallando los errores por fila sin abortar el lote completo.
* **Idempotencia dura en base de datos:** Uso de `UPSERT` (`ON CONFLICT DO UPDATE`) para que subir el mismo CSV múltiples veces nunca duplique lecturas.

### Módulo 3: Motor de Estadísticas y "Wrapped" Anual
* **Volumen y Ritmo:** Total de libros y páginas leídas en el año, promedio de páginas por día, calificación promedio otorgada, y libro más largo / más corto del año.
* **Rachas y Estacionalidad:** Mes más lector, distribución mensual de lecturas (`booksPerMonth`) y racha más larga de meses consecutivos leyendo.
* **Preferencias:** Top géneros literarios (con conteo y porcentaje) y Top autores más leídos (por cantidad de libros y páginas totales).
* **Arquetipo Lector Determinístico:** Asignación automática de una personalidad lectora según reglas de prioridad:
  1. `TOME_DEVOURER` (*Devorador de Tochos Épicos*)
  2. `SPRINTER_READER` (*Velocista Literario*)
  3. `GENRE_SPECIALIST` (*Maestro Absoluto de {Género}*)
  4. `AUTHOR_LOYALIST` (*Fan Incondicional de {Autor}*)
  5. `HARSH_CRITIC` (*Crítico Implacable*)
  6. `ECLECTIC_EXPLORER` (*Explorador Ecléctico* — por defecto)

### Módulo 4: Tarjeta Compartible (Shareable Snapshot)
* **Enlace público de solo lectura:** Generación de un token único (`/share/{share_token}`) cacheado en Redis para compartir el resumen anual sin exponer la cuenta del usuario ni impactar PostgreSQL.
* **Exportación visual en cliente:** Captura de las tarjetas del Wrapped desde el navegador para compartir en redes sociales.

### Módulo 5: Catálogo Comunitario (Alta Manual estilo StoryGraph)
* **Búsqueda previa en catálogo local:** Consulta rápida por título o autor para verificar si el libro ya existe antes de darlo de alta.
* **Alta manual de libros e indies:** Creación de libros que no existen en OpenLibrary (con ISBN real o sintético `SYNTH-...`), incluyendo portada optimizada en el cliente (`.webp` < 150 KB subida a S3), descripción y géneros.
* **Efecto red:** Los libros dados de alta por la comunidad (`source = 'COMMUNITY'`) quedan disponibles en PostgreSQL y Redis para enriquecer futuras importaciones CSV de otros usuarios.
* **Registro de lectura opcional:** Posibilidad de marcar el libro como "Ya leído" al crearlo, actualizando el historial del usuario y recalculando su Wrapped anual.

---

## 3. Decisiones de Producto y Arquitectura para el MVP

1. **Identidad de Usuario sin Fricción:** Uso de **Sesiones Anónimas firmadas (Guest UUID / JWT sin registro obligatorio)** o **Login con 1 clic (Google OAuth2 / Cognito)** para evitar el abandono antes de subir el CSV.
2. **Monolito Modular en Backend:** Un único repositorio y artefacto `.jar` en Spring Boot capaz de ejecutarse con perfiles separados (`api` y `worker`) para simplificar el desarrollo y despliegue del MVP.
3. **Versionado de Esquema con Flyway:** Migraciones SQL automáticas (`V1__initial_schema.sql`) desde el primer sprint.

---

## 4. Plan de Construcción del MVP (4 Sprints)

* **Sprint 1 — Entorno Local 100% Dockerizado:** Configuración de `docker-compose.yml` con PostgreSQL, Redis y LocalStack (S3 + SQS + DLQ), más migraciones base con Flyway.
* **Sprint 2 — Esqueleto Spring Boot + Ingesta + Frontend Uploader:** Creación del proyecto Java (`Spring Cloud AWS`, `Data JPA`, `Data Redis`, `Resilience4j`), generación de *Presigned URLs* hacia S3 local, disparo de eventos a SQS y pantalla de carga CSV en React.
* **Sprint 3 — Worker Resiliente, Analíticas, Catálogo y UI Stories:** Implementación del consumidor SQS en streaming, integración con Redis/OpenLibrary con *Circuit Breaker*, *Upsert* en PostgreSQL, cálculo del JSONB del Wrapped, endpoints de catálogo manual y renderizado del carrusel de Stories en React.
* **Sprint 4 — Empaquetado, CI/CD y Despliegue Cloud:** Creación del `Dockerfile` multi-stage, scripts de Terraform (VPC, RDS, ElastiCache, S3, SQS/DLQ, CloudFront) y pipeline en GitHub Actions.

---

## 5. Criterios de Aceptación del MVP (Definition of Done) y Harness Automatizado

Para dar por concluido el MVP, el sistema debe superar estas **4 pruebas de estrés y resiliencia**, las cuales cuentan con un **Harness de Pruebas Automatizadas en Python** ubicado en [`qa-harness/`](file:///C:/Users/Noxie-PC/Documents/Lectometroapp/qa-harness/README.md) preparado para ejecutarse secuencialmente en `local` y `stage` (`python qa-harness/run_harness.py --env local`):

1. **Prueba de Memoria Constante (Claim Check + Streaming) — [`test_01_constant_memory.py`](file:///C:/Users/Noxie-PC/Documents/Lectometroapp/qa-harness/tests/test_01_constant_memory.py):** Subir un CSV de 1.000 libros con el contenedor de Spring Boot limitado a `-Xmx256m` de RAM sin producir `OutOfMemoryError`, muestreando `/actuator/metrics/jvm.memory.used` durante todo el procesamiento.
2. **Prueba de Idempotencia Doble — [`test_02_double_idempotency.py`](file:///C:/Users/Noxie-PC/Documents/Lectometroapp/qa-harness/tests/test_02_double_idempotency.py):** Ejecutar dos peticiones concurrentes con el mismo CSV y luego re-subir el archivo modificado con 2 libros nuevos; la tabla `user_reads` debe contener exactamente `N + 2` registros sin duplicados.
3. **Prueba de Caída de Terceros (Circuit Breaker) — [`test_03_circuit_breaker.py`](file:///C:/Users/Noxie-PC/Documents/Lectometroapp/qa-harness/tests/test_03_circuit_breaker.py):** Bloquear el acceso a `openlibrary.org` (simulando respuestas HTTP `503` con WireMock); tras 10 llamadas fallidas, el circuito debe abrirse (`OPEN`), completar la importación en menos de 3 segundos usando el *Fallback* y marcar `needs_enrichment = true`.
4. **Prueba de Envenenamiento de Cola (DLQ) — [`test_04_dlq_poison_pill.py`](file:///C:/Users/Noxie-PC/Documents/Lectometroapp/qa-harness/tests/test_04_dlq_poison_pill.py):** Enviar un evento corrupto a `reading-imports-queue`; tras 3 intentos fallidos (`maxReceiveCount = 3`), el mensaje debe moverse automáticamente a `reading-imports-dlq`.

---

## 6. Fuera del Alcance del MVP (Hoja de Ruta Post-MVP)

Las siguientes funcionalidades quedan explícitamente **fuera del MVP inicial** y forman parte de las fases evolutivas posteriores:

| Etapa | Funcionalidad Post-MVP | Tecnologías Objetivo |
| :--- | :--- | :--- |
| **V1.2** | **Gamificación: Avatares Desbloqueables por Retos Lectores** | **Rule Engine (`AvatarChallengeRule`)** + **State Machine de Retos** + **Catálogo Semilla de Premios** |
| **V1.5** | Barra de progreso en tiempo real sin Polling HTTP | **SSE (Server-Sent Events)** o WebSockets + **Redis Pub/Sub** |
| **V2.0** | Renderizado Server-Side de tarjetas PNG/WebP dinámicas (OpenGraph) | **EventBridge / SNS** + **AWS Lambda (Node.js / Satori / Puppeteer)** + **CloudFront** |
| **V2.5** | Recomendaciones semánticas por IA y match de "Alma Gemela Lectora" | **PostgreSQL `pgvector`** (`VECTOR(1536)` + índices HNSW) + **Amazon Bedrock / LLMs** |
| **V3.0** | Sincronización continua, garantía cero pérdida de eventos y seguridad de borde | **Transactional Outbox Pattern** + **Kafka / Debezium (CDC)** + **AWS WAF** + **Bucket4j** + **OpenTelemetry** |

---

### 6.1 Detalle Post-MVP (V1.2): Sistema de Avatares Desbloqueables por Retos

Evolución del arquetipo lector único del MVP hacia un **sistema coleccionable de Avatares e Insignias por Retos**:

1. **Mecánica de Desbloqueo y Selección:**
   * En lugar de asignar un único arquetipo excluyente, el usuario desbloquea **todos los avatares cuyos retos haya cumplido** (anualmente o en su historial histórico).
   * En la diapositiva final del Wrapped (`SlideArchetype.tsx`) y en su perfil ("Vitrina de Avatares"), el usuario puede elegir qué avatar desbloqueado equiparse antes de compartir su tarjeta, además de visualizar barras de progreso de los retos pendientes (ej. *"4/5 libros de Ciencia Ficción"*).

2. **Categorías de Retos y Origen de Datos:**
   * **Volumen y Formato:** *Devorador de Tochos* ($\ge 3$ libros de $>600$ págs.), *Velocista Literario* ($\ge 50$ libros al año).
   * **Ritmo y Constancia:** *Guardián de la Llama* (racha de 6 o 12 meses consecutivos leyendo).
   * **Dominio de Género:** *Cibernauta* (Sci-Fi), *Archi-Mago* (Fantasía), *Detective Noir* (Misterio/Policial), *Nigromante* (Terror), etc., a partir de `books.genres[]`.
   * **Fidelidad de Autor:** *Acólito Literario* ($\ge 5$ libros de un mismo autor).
   * **Época y Libros Premiados:**
     * *Crononauta Clásico:* $\ge 3$ libros con `publish_year < 1950`.
     * *Coleccionista de Laureles (Libros Premiados):* $\ge 3$ libros ganadores de premios literarios (Hugo, Nebula, Pulitzer, Booker, Nobel, etc.), detectados cruzando las etiquetas `subjects` de OpenLibrary (`"Hugo Award Winner"`, `"Pulitzer Prize"`, etc.) y una tabla/JSON semilla local de obras premiadas.

3. **Diseño Técnico (Rule Engine + Máquina de Estados por Reto):**
   * **Máquina de Estados del Reto (`ChallengeStatus`):**
     $$\text{LOCKED (0\%)} \longrightarrow \text{IN\_PROGRESS (1\% - 99\%)} \longrightarrow \text{UNLOCKED (100\%)} \longleftrightarrow \text{EQUIPPED}$$
   * **Patrón *Specification / Rule Engine* en Backend:** Interfaz `AvatarChallengeRule` con evaluación desacoplada por cada reto y niveles de rareza (`COMMON`, `RARE`, `EPIC`, `LEGENDARY`).
   * **Persistencia:** Tabla `user_avatars` / `user_challenges` en PostgreSQL y bloque extendido `avatars: { featuredAvatar, unlocked[], inProgress[] }` en el payload del Wrapped.


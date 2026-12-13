# Reading Wrapped (Lectómetro) — Visión Técnica y de Arquitectura

Documento de apoyo para presentación a stakeholders: resume **qué resuelve la plataforma**, **cómo funciona por dentro** y **por qué las decisiones técnicas elegidas permiten escalar con bajo costo y alta confiabilidad**.

---

## 1. Propuesta de Valor y Experiencia de Usuario

**Reading Wrapped** transforma el historial de lectura de un usuario (exportado de **Goodreads**, **StoryGraph** o cargado manualmente) en un resumen anual interactivo y compartible, al estilo *Spotify Wrapped*.

Desde el punto de vista del producto, la arquitectura fue diseñada alrededor de **4 pilares**:

1. **Cero fricción al entrar:** el usuario puede usar la app de inmediato con una sesión anónima firmada (sin registro obligatorio en el MVP).
2. **Importación rápida y sin bloqueos:** subir un historial con cientos o miles de libros nunca traba la aplicación.
3. **Resiliencia ante terceros:** si la API externa de libros (*OpenLibrary*) está lenta o caída, el usuario igual recibe su Wrapped y los datos faltantes se completan solos después.
4. **Respuesta instantánea al compartir:** el dashboard y los enlaces públicos compartibles responden en **menos de 2 milisegundos**, listos para picos virales.

---

## 2. Arquitectura General (Vista de Alto Nivel)

La aplicación utiliza un **Monolito Modular en Java 21 + Spring Boot**: es un único paquete simple de mantener, pero diseñado para ejecutarse en **dos roles independientes** según la demanda:

* **Rol `API`:** atiende las peticiones rápidas de la web/app (sesiones, búsqueda de libros, estado de importación y consulta del Wrapped).
* **Rol `Worker`:** procesa el trabajo pesado en segundo plano (lectura de CSVs, consulta a APIs externas y cálculo de estadísticas).

```mermaid
flowchart LR
    U["Usuario (Web / App)"] -->|"1. Pide URL de subida y consulta Wrapped"| API["Backend API (Java 21)"]
    U -->|"2. Sube CSV o portada directo"| S3["Amazon S3 (Archivos)"]
    S3 -->|"3. Avisa nuevo CSV"| SQS["Amazon SQS (Cola de tareas)"]
    SQS -->|"4. Reparte trabajo"| W["Backend Worker"]
    W -->|"Enriquece metadatos"| OL["OpenLibrary API (Resilience4j)"]
    W -->|"Guarda datos y snapshots"| PG["PostgreSQL (Base principal)"]
    W -->|"Cachea resultados"| R["Redis (Memoria rápida + Locks)"]
    API <-->|"Lectura < 2ms / Locks"| R
    API <-->|"Consultas y respaldo"| PG
```

### Piezas del Stack en una línea

| Tecnología | Rol en la plataforma | Beneficio para el negocio |
| :--- | :--- | :--- |
| **Java 21 + Spring Boot** | Motor principal con *Virtual Threads* (alta concurrencia). | Código robusto, maduro y capaz de atender muchas operaciones simultáneas con bajo consumo de hardware. |
| **PostgreSQL + Flyway** | Base de datos relacional con migraciones versionadas. | Integridad total de datos, búsquedas rápidas de libros y trazabilidad de cada importación. |
| **Amazon S3** | Almacenamiento de CSVs y portadas (subida directa con URLs prefirmadas). | El servidor nunca carga archivos pesados en RAM: reduce costos y evita caídas por memoria. |
| **Amazon SQS** | Cola de mensajería duradera + cola de errores (*DLQ*). | Desacopla la subida del procesamiento y permite escalar workers en picos de tráfico sin perder archivos. |
| **Redis** | Memoria ultrarrápida para caché y bloqueos distribuidos. | Respuestas instantáneas (`< 2 ms`) y garantía de que un mismo archivo nunca se procese dos veces. |
| **Resilience4j** | Escudo de tolerancia a fallos frente a APIs externas. | Protege la app si *OpenLibrary* se satura o se cae. |

---

## 3. Cómo Viajan los Datos: S3 + SQS (Procesamiento sin Bloqueos)

Para evitar que un archivo grande sature el servidor web, usamos el patrón **Claim Check**:

1. **Subida directa:** el usuario pide permiso a la `API`, recibe una **URL prefirmada** válida por 5 minutos y sube su CSV (o imagen de portada) directo a **Amazon S3**.
2. **Aviso automático vía SQS:** apenas el archivo llega a S3, se genera automáticamente un mensaje en la cola **`reading-imports-queue`**.
3. **Procesamiento en streaming:** un `Worker` toma el mensaje y lee el CSV línea por línea (*streaming*), manteniendo un uso mínimo y constante de memoria sin importar el tamaño del archivo.
4. **Red de seguridad (DLQ):** si un mensaje viene corrupto y falla 3 veces, SQS lo aparta automáticamente en una **Dead Letter Queue (`reading-imports-dlq`)** para que nunca frene a los demás usuarios.

> **¿Por qué SQS y no hacerlo directo en la API?**  
> Si 100 usuarios suben sus historiales a la vez, la API responde al instante y SQS ordena la fila para que los workers procesen todo en paralelo de forma controlada, sin perder ningún archivo aunque un contenedor se reinicie.

---

## 4. Para Qué Usamos Redis (Caché y Locks)

Mientras **SQS** asegura que *ningún trabajo se pierda*, **Redis** cumple dos roles clave en memoria: **acelerar lecturas** y **evitar duplicados en paralelo**.

### A. Caché de alta velocidad
| Qué guarda | Duración | Para qué sirve |
| :--- | :--- | :--- |
| **Ficha de cada libro** (`book:isbn:*`) | 30 días | Evita consultar PostgreSQL o OpenLibrary dos veces por el mismo libro. Si 1.000 usuarios leyeron *Dune*, solo se busca una vez. |
| **Wrapped anual del usuario** (`wrapped:{user}:{year}`) | 24 horas | Sirve todo el resumen anual en `< 2 ms` sin recalcular estadísticas en vivo (*patrón CQRS*). |
| **Wrapped compartido** (`wrapped:share:{token}`) | 24 horas | Soporta picos de visitas cuando un usuario comparte su enlace en redes sociales. |

### B. Locks distribuidos (control de concurrencia)
| Qué bloquea | Duración | Qué problema evita |
| :--- | :--- | :--- |
| **Subida duplicada del mismo CSV** | 10 min | Si el usuario hace doble clic o reintenta el mismo archivo, el sistema detecta el trabajo activo (`409 Conflict`) y le devuelve el progreso en curso. |
| **Ejecución simultánea en Workers** | 10 min | Si SQS entrega un aviso duplicado, garantiza que solo un worker procese ese CSV. |
| **Job programado de enriquecimiento** | 55 seg | Si hay varios workers corriendo en paralelo, asegura que solo uno ejecute el lote de reintentos en cada ciclo. |

*(Si Redis llegara a fallar temporalmente, las lecturas de caché caen de forma transparente a PostgreSQL sin interrumpir al usuario).*

---

## 5. Procesos en Segundo Plano (Jobs)

La plataforma opera con **3 procesos asíncronos** bien definidos:

| Proceso / Job | Cuándo corre | Qué hace | Impacto en el usuario |
| :--- | :--- | :--- | :--- |
| **1. Job de Importación de CSV** | Al subir un archivo a S3 (vía SQS). | Detecta si el archivo es Goodreads o StoryGraph, procesa libros leídos, enriquece portadas/géneros, guarda lecturas, calcula los Wrapped anuales y actualiza el avance cada 25 filas. | El usuario ve una barra de progreso en tiempo real y, si hay alguna fila con fecha corrupta, el resto del archivo se importa igual (*Éxito Parcial*). |
| **2. Job de Re-enriquecimiento** | Automáticamente cada 60 segundos (`@Scheduled`). | Busca libros que no pudieron enriquecerse por caídas temporales de OpenLibrary y reintenta por lotes (rotando la cola para no atascarse). Cuando los completa, actualiza los Wrapped afectados. | Los libros se completan solos en segundo plano con portadas y géneros reales, sin que el usuario tenga que volver a subir nada. |
| **3. Recálculo de Wrapped** | Al instante en segundo plano (`@Async`) al cargar un libro manual o enriquecer uno pendiente. | Vuelve a generar el resumen del año afectado y refresca la caché en Redis. | El Wrapped siempre está actualizado sin hacer esperar al usuario al guardar un libro. |

---

## 6. Lógica de Negocio Clave

### A. Soporte Multi-Formato sin Configuración
El motor inspecciona la cabecera del CSV y selecciona automáticamente el parser correcto:
* **Goodreads:** filtra libros efectivamente leídos (`Exclusive Shelf = read`), limpia formatos propios de exportación (`="978..."`) y valida fechas de lectura.
* **StoryGraph:** interpreta estados `read`, rangos de fechas y múltiples relecturas.

### B. Catálogo Global y Comunitario sin Duplicados
Todos los usuarios comparten y enriquecen un catálogo común protegido por **4 capas anti-duplicados**:
1. **Unificación de ISBN:** convierte ISBN-10 a ISBN-13 y, si un libro indie/viejo no tiene ISBN, genera un código sintético único y determinístico (`SYNTH-...`) a partir del título y autor normalizados.
2. **Búsqueda en vivo antes de crear:** buscador rápido por título, autor o ISBN (con índices de texto parcial `pg_trgm`).
3. **Fusión inteligente en base de datos:** al recibir nuevos datos de un libro existente, solo rellena campos vacíos sin pisar portadas o sinopsis ya cargadas.
4. **Historial idempotente:** si un usuario sube el mismo CSV varias veces, nunca se duplican sus lecturas.

### C. Resiliencia frente a OpenLibrary
Las consultas externas están protegidas con **3 capas de Resilience4j**:
* **Rate Limiter:** limita a 5 llamadas/segundo para no ser bloqueados por OpenLibrary.
* **Retry inteligente:** reintenta hasta 3 veces con espera exponencial aleatoria ante errores temporales (`503`, `429`, timeouts).
* **Circuit Breaker + Fallback:** si OpenLibrary falla de forma sostenida, corta las llamadas durante 30 segundos, guarda el libro con los datos del CSV para **no frenar la importación** y lo deja marcado para el Job de Re-enriquecimiento.

### D. Motor de Reading Wrapped y Arquetipos Lectores
Para cada año con lecturas, el motor pre-calcula:
* **Resumen:** total de libros, páginas leídas, promedio diario, calificación promedio, libro más largo y más corto.
* **Estacionalidad:** libros por mes, mes récord y racha más larga de meses consecutivos leyendo.
* **Preferencias:** Top géneros (con porcentaje) y Top autores.
* **Arquetipo Lector (reglas determinísticas en orden de prioridad):**
  1. **Devorador de Tochos Épicos** (`>= 500` págs. promedio y `>= 10` libros)
  2. **Velocista Literario** (`>= 50` libros y `< 280` págs. promedio)
  3. **Maestro Absoluto de [Género]** (`>= 60%` de lecturas en un mismo género)
  4. **Fan Incondicional de [Autor]** (`>= 5` libros de un mismo autor)
  5. **Crítico Implacable** (promedio de calificación `<= 2.8`)
  6. **Explorador Ecléctico** *(perfil por defecto)*
* **Enlace compartible:** cada Wrapped genera un token público de solo lectura listo para compartir en redes.

---

## 7. Seguridad, Monitoreo y Escalabilidad en la Nube

* **Sesiones firmadas y listas para crecer:** hoy funciona con sesiones anónimas firmadas y JWT (HS256) para eliminar fricción en el MVP, con camino directo a sumar login social OAuth2 (Google / AWS Cognito).
* **Errores estandarizados:** toda la API responde bajo el estándar internacional **RFC 7807**, facilitando el manejo de errores en el frontend.
* **Observabilidad integrada:** endpoints de salud (*liveness* y *readiness*) y estado de Circuit Breakers mediante Spring Boot Actuator, listos para orquestadores (AWS ECS / Kubernetes).
* **Diseño Cloud-Native en AWS:** preparado para desplegar en contenedores Docker ligeros (JRE 21), con roles IAM sin credenciales hardcodeadas y escalado independiente entre `API` (tráfico web) y `Worker` (procesamiento de CSVs).

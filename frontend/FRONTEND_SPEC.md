# Especificación Técnica de Frontend — Reading Wrapped (React + Vite PWA)

## 1. Stack Tecnológico y Arquitectura

* **Framework y Build Tool:** React 18+ con TypeScript, **Vite** y **Tailwind CSS** (`lucide-react` para iconografía).
* **Formato de Entrega:** Progressive Web App (**PWA**) mediante `vite-plugin-pwa` (orientación portrait, instalable en móvil).
* **Animaciones e Interacción:** **Framer Motion** para la experiencia interactiva tipo "Stories" (avance por tap/swipe y pausa al mantener presionado).
* **APIs del Navegador y Utilidades:**
  * **Web Crypto API (`crypto.subtle.digest`):** Cálculo nativo de hash `SHA-256` del archivo CSV antes de subirlo, sin librerías externas.
  * **HTML5 `<canvas>` nativo (`canvas.toBlob`):** Compresión y redimensionado en cliente de portadas subidas manualmente a formato `.webp` (`<= 600x900 px`, `< 150 KB`, con fallback al MIME real generado si el navegador no soporta codificación WebP, validando `<= 1 MB`).
  * **`html-to-image` + Web Share API (`navigator.share`):** Captura del DOM de las tarjetas del Wrapped para descargar o compartir directamente en redes sociales.

---

## 2. Estructura de Carpetas del Frontend

```text
frontend/
├── public/
│   ├── icon-192.png
│   └── icon-512.png
├── src/
│   ├── api/
│   │   └── wrappedClient.ts          # Cliente HTTP hacia /api/v1 y PUT binario directo a S3
│   ├── components/
│   │   ├── uploader/
│   │   │   ├── CsvDropzone.tsx       # Selección de archivo CSV, validación (<= 5MB) y cálculo SHA-256
│   │   │   └── ProgressBar.tsx       # Polling de estado cada 2s con barra animada y reporte de errores
│   │   ├── stories/
│   │   │   ├── StoryDeck.tsx         # Contenedor Framer Motion con avance por tap/swipe
│   │   │   ├── SlideSummary.tsx      # Diapositiva 1: Total de libros, páginas, ritmo diario y extremos
│   │   │   ├── SlideGenres.tsx       # Diapositiva 2: Estacionalidad, racha, top géneros y autores
│   │   │   └── SlideArchetype.tsx    # Diapositiva 3: Arquetipo lector + botón Compartir
│   │   └── catalog/
│   │       ├── BookSearchModal.tsx   # Buscador con debounce contra /api/v1/catalog/books/search
│   │       └── ManualBookForm.tsx    # Alta manual de libros + compresión WebP de portada
│   ├── utils/
│   │   ├── fileHash.ts               # Cálculo de SHA-256 nativo (Web Crypto API)
│   │   ├── imageCompressor.ts        # Redimensionado a 600x900px WebP en cliente
│   │   └── shareCard.ts              # Captura DOM con html-to-image + navigator.share
│   ├── App.tsx
│   └── main.tsx
├── index.html
├── package.json
├── tsconfig.json
└── vite.config.ts
```

---

## 3. Flujos Principales y Especificación de Módulos

### 3.1 Gestión de Identidad sin Fricción (Sesión Anónima Firmada vía Backend)
* El backend expone `POST /api/v1/auth/guest-session` (`201 Created`) para emitir sesiones anónimas firmadas criptográficamente (HMAC-SHA256) sin requerir registro en el MVP.
* **Respuesta del backend:** `{ userId, signedGuestId, token, expiresInSeconds, expiresAt }`, donde `token` es un JWT HS256 (TTL por defecto: 30 días) y `signedGuestId` tiene formato `<uuid>.<hmac>`.
* Al iniciar la PWA, el cliente verifica si posee una sesión válida y no expirada en `localStorage`; si no existe (o si falta poco para vencer), invoca `POST /api/v1/auth/guest-session` (enviando el `X-User-Id` previo si ya existía para conservar identidad/historial al migrar a token firmado).
* Todas las peticiones autenticadas hacia `/api/v1/*` incluyen `Authorization: Bearer <token>` (y opcionalmente `X-User-Id: <signedGuestId>`).
* Si cualquier endpoint responde `401 Unauthorized` (token expirado o firma inválida), el cliente renueva la sesión mediante `POST /api/v1/auth/guest-session` y reintenta la operación una vez.
* *(Post-MVP / Fuera de alcance actual del backend):* Integración con OAuth2 (Google / AWS Cognito).

### 3.2 Flujo de Ingesta de CSV, Errores RFC 7807 y Máquina de Estados en UI (Claim Check Pattern)
Para evitar estados inconsistentes en React (múltiples flags booleanos simultáneos), el componente de subida se modela con una **Máquina de Estados Finita mediante `useReducer` y Uniones Discriminadas en TypeScript**:
* **Estados del Uploader:** `IDLE` $\rightarrow$ `COMPUTING_HASH` $\rightarrow$ `REQUESTING_PRESIGNED_URL` $\rightarrow$ `UPLOADING_TO_S3` $\rightarrow$ `POLLING_STATUS` $\rightarrow$ (`READY_SUCCESS` | `READY_WITH_WARNINGS` | `ERROR`).
* **Contrato de Errores (RFC 7807 `ProblemDetail`):** Todos los errores del backend (`400`, `401`, `404`, `500`) devuelven `{ title, status, detail, instance, timestamp, fieldErrors? }`. El cliente HTTP (`wrappedClient.ts`) debe parsear este formato de manera uniforme y exponer `fieldErrors` para validación en formularios.

1. **Selección, Drag & Drop y Validación Local (`CsvDropzone.tsx`):**
   * Soporta selección por clic y arrastre real (*Drag & Drop* con feedback visual).
   * Verifica extensión `.csv`, archivo no vacío (`fileSizeBytes > 0`) y tamaño máximo `<= 5 MB` (`5,242,880` bytes).
   * Permite seleccionar el formato (`GOODREADS`, `STORYGRAPH` o `AUTO`). El backend acepta `GOODREADS | STORYGRAPH | AUTO` y el worker siempre detecta la estrategia inspeccionando la cabecera real del CSV (`Exclusive Shelf`/`Book Id` vs `Read Status`/`ISBN/UID`).
2. **Cálculo de Huella Digital (`src/utils/fileHash.ts`):**
```typescript
export async function computeFileSha256(file: File): Promise<string> {
  const arrayBuffer = await file.arrayBuffer();
  const hashBuffer = await crypto.subtle.digest('SHA-256', arrayBuffer);
  const hashArray = Array.from(new Uint8Array(hashBuffer));
  return hashArray.map((b) => b.toString(16).padStart(2, '0')).join('');
}
```
3. **Solicitud de Permiso (`POST /api/v1/imports/presigned-url`):**
   * Envía `{ fileName, fileSha256, fileSizeBytes, sourceFormat }`.
   * Si recibe `201 Created`, obtiene `{ jobId, uploadUrl, s3Key, expiresInSeconds, status: "PENDING" }`.
   * Si recibe `409 Conflict` (el mismo archivo ya se está procesando por el lock en Redis), devuelve `{ jobId, uploadUrl: null, s3Key, expiresInSeconds: 0, status }`: el cliente omite el `PUT` a S3 y pasa directamente a `POLLING_STATUS` con el `jobId` devuelto.
4. **Subida Directa a S3 (`PUT` binario):**
   * Ejecuta `fetch(uploadUrl, { method: 'PUT', body: file, headers: { 'Content-Type': 'text/csv' } })` directamente hacia Amazon S3 (o LocalStack en desarrollo).

### 3.3 Seguimiento del Procesamiento (`ProgressBar.tsx`)
* Realiza *polling* cada **2 segundos** a `GET /api/v1/imports/{jobId}/status` (con tolerancia a fallos transitorios de red antes de abortar).
* Actualiza la barra de progreso con `progressPercentage` (el backend actualiza contadores cada 25 filas y al finalizar).
* Transiciones según `status`:
  * `PENDING` / `PROCESSING`: Muestra animación de carga y conteo de filas procesadas/fallidas en vivo.
  * `COMPLETED`: Si `processedRows > 0`, redirige automáticamente al `StoryDeck` (o permite abrirlo); si `processedRows === 0`, muestra aviso claro indicando que el CSV no contenía lecturas con estado `read` y fecha válida (evitando navegar a un Wrapped que devolvería `404`).
  * `PARTIAL_SUCCESS`: Permite abrir el Wrapped anual mostrando un aviso no bloqueante con el detalle de las filas omitidas (`errors[]`: `rowNumber`, `rawIdentifier` y `reason`, hasta 100 errores).
  * `FAILED`: Muestra alerta de error (del propio job o `ProblemDetail`) con opción de reintentar.

### 3.4 Experiencia Interactiva "Reading Wrapped" (`StoryDeck.tsx`)
Consume `GET /api/v1/wrapped/{year}` (o `GET /api/v1/wrapped/shared/{shareToken}` para visitantes externos sin requerir sesión) y controla su reproducción mediante una **Máquina de Estados en UI** (`LOADING_DATA` $\rightarrow$ `PLAYING_SLIDE` $\leftrightarrow$ `PAUSED_BY_HOLD` $\rightarrow$ `GENERATING_SHARE_IMAGE` $\rightarrow$ `FINISHED_DECK`) para pausar el temporizador mientras el usuario mantiene presionada la pantalla o exporta una tarjeta:
* **Navegación e Interacción:** Avance/retroceso mediante tap lateral, swipe horizontal (`Framer Motion`) y botones accesibles; barras superiores con progreso animado sincronizado con la pausa (`onPointerDown` / `onPointerUp` / `onPointerCancel` sin interferir con botones interactivos).
* **Selector de Año Dinámico:** Calcula años disponibles dinámicamente desde el año actual y recarga correctamente el `StoryDeck` (`LOADING_DATA`) al cambiar el año.
* **`SlideSummary.tsx`:** Muestra `totalBooks`, `totalPages`, `averagePagesPerDay`, `averageRatingGiven`, y comparativa visual entre `longestBook` y `shortestBook` (ambos y sus `coverUrl` pueden ser `null`; las imágenes deben usar `crossOrigin="anonymous"` para compatibilidad con captura en canvas).
* **`SlideGenres.tsx`:** Gráfico de barras con `booksPerMonth` (12 meses), `topMonth` (localizado al español desde el enum `JANUARY`..`DECEMBER` que devuelve el backend), `longestStreakMonths`, `topGenres` (hasta 5, con porcentajes) y `topAuthors` (hasta 5).
* **`SlideArchetype.tsx`:** Tarjeta final con diseño coleccionable que destaca `archetype.code`, `archetype.title`, `archetype.description`, resumen compacto y acciones para compartir. En modo visitante (`/share/{shareToken}`), es de solo lectura: reutiliza directamente el enlace compartido actual sin llamar a `POST /api/v1/wrapped/{year}/share` y muestra un CTA para que el visitante cree su propio Wrapped.

### 3.5 Compartición de Tarjetas y Enlace Público (`src/utils/shareCard.ts`)
* **Enlace Público (usuario dueño):** Invoca `POST /api/v1/wrapped/{year}/share` para obtener `{ shareUrl, shareToken }` (`/share/{shareToken}`) y copiarlo al portapapeles. En modo visitante (`/share/{shareToken}`), copia la URL pública actual directamente.
* **Exportación de Imagen para Stories:** Convierte el nodo DOM de la diapositiva activa a imagen PNG con `html-to-image` e invoca `navigator.share({ files: [imageFile], title, text, url: shareUrl })` en dispositivos móviles compatibles (con descarga directa como *fallback* en escritorio).

### 3.6 Catálogo Comunitario y Alta Manual de Libros (`catalog/`)
1. **Búsqueda Previa y Selección de Libros Existentes (`BookSearchModal.tsx`):**
   * Consulta `GET /api/v1/catalog/books/search?q={query}` con *debounce* (300ms) por título, autor o ISBN-13 (y soporta `q` vacío para mostrar los últimos 20 libros del catálogo comunitario).
   * Permite **seleccionar un libro ya existente** en el catálogo para registrarlo como leído (sin obligar a re-ingresar todos sus metadatos ni duplicarlo) o pasar al alta manual si no existe.
2. **Compresión de Portada en el Cliente (`src/utils/imageCompressor.ts`):**
   * Antes de subir una foto de portada tomada desde el móvil (4–8 MB), la redimensiona en un `<canvas>` a máximo `600x900 px` exportándola como `image/webp` (`calidad ~0.8`, objetivo `< 150 KB`), validando siempre que el archivo final no supere el límite del backend (`1 MB`) y respetando el `blob.type` real soportado por el navegador (`image/webp`, `image/jpeg` o `image/png`).
3. **Subida de Portada y Creación/Lectura del Libro (`ManualBookForm.tsx`):**
   * Paso 1 (opcional, si hay portada nueva): `POST /api/v1/catalog/books/cover-upload-url` enviando `{ bookId?, contentType, fileSizeBytes }` (`contentType` en `["image/webp", "image/jpeg", "image/png"]`, `<= 1,048,576` bytes).
   * Paso 2: `PUT` binario de la imagen hacia `uploadUrl` en S3 usando el mismo `contentType`.
   * Paso 3: `POST /api/v1/catalog/books` enviando `title`, `author`, `isbn` (opcional; si falta, el backend genera `SYNTH-...`), `description`, `pageCount`, `publishYear`, `genres`, `coverUrl: publicCoverUrl` y el bloque opcional `markAsRead: { enabled, dateRead, userRating }`.
   * **Sincronización con Wrapped:** Cuando `markAsRead.enabled === true`, el backend hace upsert en `user_reads` y dispara de forma asíncrona (`@Async` post-commit) la invalidación de caché y el recálculo de `wrapped_snapshots` para el año de `dateRead`. El frontend debe actualizar el año seleccionado al año de `dateRead` y refrescar/reintentar suavemente el Wrapped si el recálculo asíncrono aún está en curso.

---

## 4. Configuración de Vite, Proxy Local y PWA (`frontend/vite.config.ts`)

```typescript
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { VitePWA } from 'vite-plugin-pwa';

export default defineConfig({
  plugins: [
    react(),
    VitePWA({
      registerType: 'autoUpdate',
      manifest: {
        name: 'Reading Wrapped',
        short_name: 'ReadWrapped',
        description: 'Tu resumen anual de hábitos de lectura',
        theme_color: '#0f172a',
        background_color: '#0f172a',
        display: 'standalone',
        orientation: 'portrait',
        icons: [
          { src: '/icon-192.png', sizes: '192x192', type: 'image/png' },
          { src: '/icon-512.png', sizes: '512x512', type: 'image/png' }
        ]
      }
    })
  ],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: true
      }
    }
  }
});
```

---

## 5. Estrategia de Despliegue y Entorno Local (LocalStack / AWS S3 + CloudFront)

* **Entorno Local (`local`):** El backend corre en `http://localhost:8080` con `app.share.public-base-url=http://localhost:5173`, y las URLs prefirmadas de subida CSV/portadas y las portadas públicas apuntan a LocalStack (`http://localhost:4566`).
* **Producción (AWS S3 + CloudFront):**
  * El build estático (`dist/`) se aloja en un bucket **Amazon S3** privado conectado a **Amazon CloudFront** mediante *Origin Access Control (OAC)*.
  * **Unificación de Dominio (Sin CORS en Producción):**
    * Comportamiento `Default (/*)` de CloudFront -> dirige al bucket S3 del Frontend (`Cache-Control: public, max-age=31536000, immutable` para assets hasheados).
    * Comportamiento `/api/*` de CloudFront -> dirige al *Application Load Balancer (ALB)* de Spring Boot en la VPC.
  * Las portadas de libros comunitarios (`covers/{bookId}.webp`) se sirven bajo la misma distribución de CloudFront para carga instantánea en las diapositivas del Wrapped.

---

## 6. Calidad y Verificación en Frontend

* Pruebas unitarias con **Vitest** (+ Testing Library) cubriendo:
  * Máquinas de estados (`uploaderReducer` y `deckReducer`).
  * Cliente HTTP (`wrappedClient.ts`): sesión firmada, renovación ante `401`, parseo RFC 7807 `ProblemDetail` y flujo `409 Conflict`.
  * Utilidades (`fileHash.ts` y `imageCompressor.ts`).

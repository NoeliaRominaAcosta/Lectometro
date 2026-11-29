# Especificación Técnica de Frontend — Reading Wrapped (React + Vite PWA)

## 1. Stack Tecnológico y Arquitectura

* **Framework y Build Tool:** React 18+ con TypeScript y **Vite**.
* **Formato de Entrega:** Progressive Web App (**PWA**) mediante `vite-plugin-pwa` (orientación portrait, instalable en móvil).
* **Animaciones e Interacción:** **Framer Motion** para la experiencia interactiva tipo "Stories" (avance por tap/swipe).
* **APIs del Navegador y Utilidades:**
  * **Web Crypto API (`crypto.subtle.digest`):** Cálculo nativo de hash `SHA-256` del archivo CSV antes de subirlo, sin librerías externas.
  * **HTML5 `<canvas>` / `browser-image-compression`:** Compresión y redimensionado en cliente de portadas subidas manualmente a formato `.webp` (`<= 600x900 px`, `< 150 KB`).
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

### 3.1 Gestión de Identidad sin Fricción (Sesión Anónima / 1-Click Auth)
* Al iniciar la PWA por primera vez, el cliente genera o recupera un identificador de sesión anónima (`X-User-Id` UUID almacenado en `localStorage` o token JWT de sesión invitado) o permite login con 1 clic (Google OAuth2).
* Todas las peticiones hacia `/api/v1/*` incluyen la cabecera `X-User-Id` (o `Authorization: Bearer <token>`).

### 3.2 Flujo de Ingesta de CSV y Máquina de Estados en UI (Claim Check Pattern)
Para evitar estados inconsistentes en React (múltiples flags booleanos simultáneos), el componente de subida se modela con una **Máquina de Estados Finita mediante `useReducer` y Uniones Discriminadas en TypeScript**:
* **Estados del Uploader:** `IDLE` $\rightarrow$ `COMPUTING_HASH` $\rightarrow$ `REQUESTING_PRESIGNED_URL` $\rightarrow$ `UPLOADING_TO_S3` $\rightarrow$ `POLLING_STATUS` $\rightarrow$ (`READY_SUCCESS` | `READY_WITH_WARNINGS` | `ERROR`).

1. **Selección y Validación Local (`CsvDropzone.tsx`):**
   * Verifica extensión `.csv` y tamaño máximo `<= 5 MB` (`5,242,880` bytes).
   * Detecta el formato (`GOODREADS` o `STORYGRAPH`) o permite seleccionarlo.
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
   * Si recibe `201 Created`, obtiene `jobId` y `uploadUrl`.
   * Si recibe `409 Conflict` (el mismo archivo ya se está procesando), recupera el `jobId` devuelto y pasa directamente a la pantalla de progreso sin volver a subir el archivo.
4. **Subida Directa a S3 (`PUT` binario):**
   * Ejecuta `fetch(uploadUrl, { method: 'PUT', body: file, headers: { 'Content-Type': 'text/csv' } })` directamente hacia Amazon S3.

### 3.3 Seguimiento del Procesamiento (`ProgressBar.tsx`)
* Realiza *polling* cada **2 segundos** a `GET /api/v1/imports/{jobId}/status`.
* Actualiza la barra de progreso con `progressPercentage` (`processedRows / totalRows`).
* Transiciones según `status`:
  * `PENDING` / `PROCESSING`: Muestra animación de carga y conteo de libros enriquecidos en vivo.
  * `COMPLETED`: Redirige automáticamente al `StoryDeck` del año correspondiente.
  * `PARTIAL_SUCCESS`: Permite abrir el Wrapped anual mostrando un aviso no bloqueante con el detalle de las filas omitidas (`errors[]`: número de fila, identificador y motivo).
  * `FAILED`: Muestra alerta de error bajo formato `ProblemDetail` con opción de reintentar.

### 3.4 Experiencia Interactiva "Reading Wrapped" (`StoryDeck.tsx`)
Consume `GET /api/v1/wrapped/{year}` (o `GET /api/v1/wrapped/shared/{shareToken}` para visitantes externos) y controla su reproducción mediante una **Máquina de Estados en UI** (`LOADING_DATA` $\rightarrow$ `PLAYING_SLIDE` $\leftrightarrow$ `PAUSED_BY_HOLD` $\rightarrow$ `GENERATING_SHARE_IMAGE` $\rightarrow$ `FINISHED_DECK`) para pausar el temporizador mientras el usuario mantiene presionada la pantalla o exporta una tarjeta:
* **`SlideSummary.tsx`:** Muestra `totalBooks`, `totalPages`, `averagePagesPerDay`, `averageRatingGiven`, y comparativa visual entre `longestBook` y `shortestBook` con sus portadas.
* **`SlideGenres.tsx`:** Gráfico de barras/radial con `booksPerMonth`, `topMonth`, `longestStreakMonths`, `topGenres` (con porcentajes) y `topAuthors`.
* **`SlideArchetype.tsx`:** Tarjeta final con diseño coleccionable que destaca `archetype.title`, `archetype.description`, resumen compacto y botón para compartir.

### 3.5 Compartición de Tarjetas y Enlace Público (`src/utils/shareCard.ts`)
* **Enlace Público:** Invoca `POST /api/v1/wrapped/{year}/share` para obtener la URL pública `/share/{shareToken}` y copiarla al portapapeles.
* **Exportación de Imagen para Stories:** Convierte el nodo DOM de la diapositiva activa a imagen PNG/WebP con `html-to-image` e invoca `navigator.share({ files: [imageFile], title: 'Mi Reading Wrapped', url: shareUrl })` en dispositivos móviles compatibles (con descarga directa como *fallback* en escritorio).

### 3.6 Catálogo Comunitario y Alta Manual de Libros (`catalog/`)
1. **Búsqueda Previa (`BookSearchModal.tsx`):**
   * Consulta `GET /api/v1/catalog/books/search?q={query}` con *debounce* (300ms) para evitar duplicar libros existentes.
2. **Compresión de Portada en el Cliente (`src/utils/imageCompressor.ts`):**
   * Antes de subir una foto de portada tomada desde el móvil (4–8 MB), la redimensiona en un `<canvas>` a máximo `600x900 px` exportándola como `image/webp` (`calidad ~0.8`, resultado `~60-150 KB`).
3. **Subida de Portada y Creación del Libro (`ManualBookForm.tsx`):**
   * Paso 1: `POST /api/v1/catalog/books/cover-upload-url` enviando `{ contentType: "image/webp", fileSizeBytes }`.
   * Paso 2: `PUT` binario de la imagen `.webp` hacia `uploadUrl` en S3.
   * Paso 3: `POST /api/v1/catalog/books` enviando título, autor, ISBN (opcional), páginas, año, géneros, `coverUrl: publicCoverUrl` y el bloque opcional `markAsRead: { enabled, dateRead, userRating }`.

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

## 5. Estrategia de Despliegue en Producción (AWS S3 + CloudFront)

* El build estático (`dist/`) se aloja en un bucket **Amazon S3** privado conectado a **Amazon CloudFront** mediante *Origin Access Control (OAC)*.
* **Unificación de Dominio (Sin CORS en Producción):**
  * Comportamiento `Default (/*)` de CloudFront -> dirige al bucket S3 del Frontend (`Cache-Control: public, max-age=31536000, immutable` para assets hasheados).
  * Comportamiento `/api/*` de CloudFront -> dirige al *Application Load Balancer (ALB)* de Spring Boot en la VPC.
* Las portadas de libros comunitarios (`covers/{bookId}.webp`) se sirven bajo la misma distribución de CloudFront para carga instantánea en las diapositivas del Wrapped.

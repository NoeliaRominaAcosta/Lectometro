export const MAX_COVER_SIZE_BYTES = 1_048_576; // 1 MB (límite del backend)

export type AllowedCoverMimeType = 'image/webp' | 'image/jpeg' | 'image/png';

const ALLOWED_MIME_TYPES: ReadonlySet<string> = new Set<AllowedCoverMimeType>([
  'image/webp',
  'image/jpeg',
  'image/png',
]);

export interface CompressedCoverResult {
  blob: Blob;
  contentType: AllowedCoverMimeType;
}

function canvasToBlob(
  canvas: HTMLCanvasElement,
  mimeType: AllowedCoverMimeType,
  quality?: number
): Promise<Blob> {
  return new Promise((resolve, reject) => {
    canvas.toBlob(
      (blob) => {
        if (!blob) {
          reject(new Error(`Fallo al exportar la portada en formato ${mimeType}`));
          return;
        }
        resolve(blob);
      },
      mimeType,
      quality
    );
  });
}

function loadImage(file: File): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const img = new Image();
    const objectUrl = URL.createObjectURL(file);

    img.onload = () => {
      URL.revokeObjectURL(objectUrl);
      resolve(img);
    };

    img.onerror = () => {
      URL.revokeObjectURL(objectUrl);
      reject(new Error('No se pudo decodificar el archivo de imagen seleccionado'));
    };

    img.src = objectUrl;
  });
}

function drawResizedCanvas(
  img: HTMLImageElement,
  maxWidth: number,
  maxHeight: number
): HTMLCanvasElement {
  const ratio = Math.min(maxWidth / img.width, maxHeight / img.height, 1);
  const width = Math.max(1, Math.round(img.width * ratio));
  const height = Math.max(1, Math.round(img.height * ratio));

  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;

  const ctx = canvas.getContext('2d');
  if (!ctx) {
    throw new Error('No se pudo inicializar el contexto 2D del Canvas');
  }

  ctx.drawImage(img, 0, 0, width, height);
  return canvas;
}

/**
 * Comprime y redimensiona una imagen en el navegador a formato WebP (<= 600x900 px)
 * respetando el MIME real generado por el navegador (fallback a JPEG si el navegador
 * no soporta encoding WebP) y garantizando un tamaño final <= 1 MB.
 */
export async function compressCoverImageToWebp(
  file: File,
  maxWidth = 600,
  maxHeight = 900,
  quality = 0.8
): Promise<CompressedCoverResult> {
  const img = await loadImage(file);

  const attemptScales = [1, 0.75];
  const attemptQualities = [quality, 0.65, 0.5];

  let lastResult: CompressedCoverResult | null = null;

  for (const scale of attemptScales) {
    const canvas = drawResizedCanvas(
      img,
      Math.round(maxWidth * scale),
      Math.round(maxHeight * scale)
    );

    for (const q of attemptQualities) {
      let blob = await canvasToBlob(canvas, 'image/webp', q);

      // Si el navegador ignoró 'image/webp' y devolvió 'image/png' (ej. Safari antiguo),
      // recodificamos a JPEG para mantener el archivo liviano y enviar un MIME real válido.
      if (blob.type !== 'image/webp') {
        blob = await canvasToBlob(canvas, 'image/jpeg', q);
      }

      const resolvedType = ALLOWED_MIME_TYPES.has(blob.type)
        ? (blob.type as AllowedCoverMimeType)
        : 'image/jpeg';

      lastResult = { blob, contentType: resolvedType };

      if (blob.size <= MAX_COVER_SIZE_BYTES) {
        return lastResult;
      }
    }
  }

  if (lastResult && lastResult.blob.size <= MAX_COVER_SIZE_BYTES) {
    return lastResult;
  }

  throw new Error(
    'La imagen de portada supera el límite máximo permitido de 1 MB incluso tras comprimirla.'
  );
}

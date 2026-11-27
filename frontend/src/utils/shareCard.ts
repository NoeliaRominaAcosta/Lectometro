import { toPng } from 'html-to-image';

/**
 * Captura el nodo DOM de la tarjeta activa del Wrapped como imagen PNG
 * e invoca la Web Share API en móvil o descarga directa en escritorio.
 */
export async function captureAndShareCard(
  element: HTMLElement,
  shareUrl: string,
  year: number
): Promise<void> {
  const dataUrl = await toPng(element, {
    cacheBust: true,
    pixelRatio: 2,
    backgroundColor: '#020617',
  });

  const res = await fetch(dataUrl);
  const blob = await res.blob();
  const fileName = `reading-wrapped-${year}.png`;
  const imageFile = new File([blob], fileName, { type: 'image/png' });

  if (
    typeof navigator !== 'undefined' &&
    navigator.canShare &&
    navigator.canShare({ files: [imageFile] })
  ) {
    await navigator.share({
      title: `Mi Reading Wrapped ${year}`,
      text: `¡Mira mi resumen lector y mi arquetipo en Reading Wrapped ${year}!`,
      url: shareUrl,
      files: [imageFile],
    });
    return;
  }

  // Fallback para escritorio: descarga directa del PNG
  const link = document.createElement('a');
  link.download = fileName;
  link.href = dataUrl;
  link.click();
}

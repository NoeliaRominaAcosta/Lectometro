import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import {
  compressCoverImageToWebp,
  MAX_COVER_SIZE_BYTES,
} from '../utils/imageCompressor';

describe('compressCoverImageToWebp', () => {
  const OriginalImage = globalThis.Image;
  const originalCreateObjectURL = URL.createObjectURL;
  const originalRevokeObjectURL = URL.revokeObjectURL;
  let mockImgWidth = 1200;
  let mockImgHeight = 1800;
  let capturedCanvasSizes: Array<{ width: number; height: number }> = [];

  beforeEach(() => {
    mockImgWidth = 1200;
    mockImgHeight = 1800;
    capturedCanvasSizes = [];

    URL.createObjectURL = vi.fn().mockReturnValue('blob:mock-cover');
    URL.revokeObjectURL = vi.fn();

    class MockImage {
      width = mockImgWidth;
      height = mockImgHeight;
      onload: (() => void) | null = null;
      onerror: (() => void) | null = null;

      set src(_value: string) {
        queueMicrotask(() => {
          this.onload?.();
        });
      }
    }

    globalThis.Image = MockImage as unknown as typeof Image;

    vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(
      function (this: HTMLCanvasElement) {
        capturedCanvasSizes.push({ width: this.width, height: this.height });
        return {
          drawImage: vi.fn(),
        } as unknown as CanvasRenderingContext2D;
      }
    );
  });

  afterEach(() => {
    globalThis.Image = OriginalImage;
    URL.createObjectURL = originalCreateObjectURL;
    URL.revokeObjectURL = originalRevokeObjectURL;
    vi.restoreAllMocks();
  });

  it('redimensiona a <= 600x900 px y devuelve image/webp cuando el navegador lo soporta', async () => {
    vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation(
      (callback, type) => {
        callback(new Blob(['webp-bytes'], { type: type || 'image/webp' }));
      }
    );

    const file = new File(['raw-img'], 'cover.jpg', { type: 'image/jpeg' });
    const result = await compressCoverImageToWebp(file);

    expect(result.contentType).toBe('image/webp');
    expect(result.blob.size).toBeLessThanOrEqual(MAX_COVER_SIZE_BYTES);
    expect(capturedCanvasSizes[0]).toEqual({ width: 600, height: 900 });
  });

  it('hace fallback a image/jpeg cuando el navegador ignora image/webp y devuelve image/png', async () => {
    const requestedMimes: string[] = [];
    vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation(
      (callback, type) => {
        requestedMimes.push(type || '');
        if (type === 'image/webp') {
          callback(new Blob(['png-fallback'], { type: 'image/png' }));
        } else {
          callback(new Blob(['jpeg-bytes'], { type: 'image/jpeg' }));
        }
      }
    );

    const file = new File(['raw-img'], 'cover.png', { type: 'image/png' });
    const result = await compressCoverImageToWebp(file);

    expect(requestedMimes).toEqual(['image/webp', 'image/jpeg']);
    expect(result.contentType).toBe('image/jpeg');
  });

  it('reduce calidad iterativamente cuando el primer intento supera 1 MB', async () => {
    const qualities: Array<number | undefined> = [];
    vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation(
      (callback, type, quality) => {
        qualities.push(quality);
        const size = qualities.length === 1 ? MAX_COVER_SIZE_BYTES + 50_000 : 80_000;
        callback(new Blob([new Uint8Array(size)], { type: type || 'image/webp' }));
      }
    );

    const file = new File(['huge-img'], 'big-cover.jpg', { type: 'image/jpeg' });
    const result = await compressCoverImageToWebp(file);

    expect(qualities).toEqual([0.8, 0.65]);
    expect(result.contentType).toBe('image/webp');
    expect(result.blob.size).toBe(80_000);
  });

  it('lanza error claro si la portada supera 1 MB en todos los intentos', async () => {
    vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation(
      (callback, type) => {
        callback(
          new Blob([new Uint8Array(MAX_COVER_SIZE_BYTES + 1024)], {
            type: type || 'image/webp',
          })
        );
      }
    );

    const file = new File(['uncompressible'], 'huge.png', { type: 'image/png' });
    await expect(compressCoverImageToWebp(file)).rejects.toThrow(/1 MB/i);
  });
});

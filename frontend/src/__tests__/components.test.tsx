import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { SlideGenres } from '../components/stories/SlideGenres';
import { SlideArchetype } from '../components/stories/SlideArchetype';
import { BookSearchModal } from '../components/catalog/BookSearchModal';
import { CsvDropzone } from '../components/uploader/CsvDropzone';
import { ProgressBar } from '../components/uploader/ProgressBar';
import { BookDto, WrappedPayload } from '../api/wrappedClient';

const fullWrapped: WrappedPayload = {
  userId: '11111111-1111-1111-1111-111111111111',
  year: 2026,
  shareToken: 'rw_2026_abc999',
  summary: {
    totalBooks: 20,
    totalPages: 6400,
    averagePagesPerDay: 17.5,
    averageRatingGiven: 4.4,
  },
  seasonality: {
    topMonth: 'JULY',
    booksPerMonth: [1, 2, 1, 2, 1, 2, 5, 2, 1, 1, 1, 1],
    longestStreakMonths: 12,
  },
  preferences: {
    topGenres: [
      { genre: 'Science Fiction', count: 8, percentage: 40 },
      { genre: 'Fantasy', count: 5, percentage: 25 },
      { genre: 'Horror', count: 3, percentage: 15 },
      { genre: 'Mystery', count: 2, percentage: 10 },
      { genre: 'Non-Fiction', count: 2, percentage: 10 },
    ],
    topAuthors: [
      { author: 'Ursula K. Le Guin', booksRead: 4, totalPages: 1200 },
      { author: 'Isaac Asimov', booksRead: 3, totalPages: 980 },
      { author: 'Mariana Enriquez', booksRead: 3, totalPages: 910 },
      { author: 'Frank Herbert', booksRead: 2, totalPages: 1100 },
      { author: 'Ted Chiang', booksRead: 2, totalPages: 520 },
    ],
  },
  archetype: {
    code: 'ECLECTIC_EXPLORER',
    title: 'Explorador Ecléctico',
    description: 'Navegaste por múltiples géneros.',
  },
};

function mockJsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

describe('Componentes Frontend — Testing Library', () => {
  const validSession = {
    userId: '11111111-1111-1111-1111-111111111111',
    signedGuestId: '11111111-1111-1111-1111-111111111111.sig',
    token: 'h.p.s',
    expiresInSeconds: 2592000,
    expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
  };

  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    localStorage.setItem('rw_guest_session_v1', JSON.stringify(validSession));
  });

  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it('SlideGenres traduce el mes pico al español y muestra hasta 5 géneros y 5 autores', () => {
    render(<SlideGenres data={fullWrapped} />);

    expect(screen.getByText(/Mes pico: Julio/i)).toBeInTheDocument();
    expect(screen.getByText('Science Fiction')).toBeInTheDocument();
    expect(screen.getByText('Non-Fiction')).toBeInTheDocument();
    expect(screen.getByText('#1 Ursula K. Le Guin')).toBeInTheDocument();
    expect(screen.getByText('#5 Ted Chiang')).toBeInTheDocument();
  });

  it('SlideArchetype en vista compartida no llama a POST /share y muestra CTA a /', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    });

    render(
      <SlideArchetype
        data={fullWrapped}
        isSharedView
        onExportImage={vi.fn().mockResolvedValue(undefined)}
      />
    );

    const ctaLink = screen.getByRole('link', {
      name: /Crea tu propio Reading Wrapped/i,
    });
    expect(ctaLink).toHaveAttribute('href', '/');

    fireEvent.click(
      screen.getByRole('button', { name: /Copiar enlace público/i })
    );

    await waitFor(() => {
      expect(writeText).toHaveBeenCalledWith(
        expect.stringContaining('/share/rw_2026_abc999')
      );
    });
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('BookSearchModal carga recientes al abrir (q="") y permite seleccionar un libro existente', async () => {
    const sampleBook: BookDto = {
      id: 'book-1',
      isbn13: '9789878433127',
      title: 'Nuestra parte de noche',
      author: 'Mariana Enriquez',
      genres: ['Horror'],
      pageCount: 672,
      needsEnrichment: false,
      source: 'COMMUNITY',
    };

    const fetchSpy = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(mockJsonResponse([sampleBook]));

    const onSelectBook = vi.fn();

    render(
      <BookSearchModal
        onClose={vi.fn()}
        onSelectBook={onSelectBook}
        onCreateNewBook={vi.fn()}
      />
    );

    const bookButton = await screen.findByText('Nuestra parte de noche');
    expect(fetchSpy).toHaveBeenCalledWith(
      '/api/v1/catalog/books/search?q=',
      expect.anything()
    );

    fireEvent.click(bookButton);
    expect(onSelectBook).toHaveBeenCalledWith(sampleBook);
  });

  it('CsvDropzone rechaza archivos vacíos (0 bytes) vía Drag & Drop', () => {
    render(<CsvDropzone onOpenWrapped={vi.fn()} />);

    const dropLabel = screen.getByText(/Arrastra o sube tu historial/i).closest('label');
    expect(dropLabel).not.toBeNull();

    const emptyCsv = new File([], 'empty.csv', { type: 'text/csv' });
    fireEvent.drop(dropLabel!, {
      dataTransfer: { files: [emptyCsv] },
    });

    expect(screen.getByText(/está vacío \(0 bytes\)/i)).toBeInTheDocument();
  });

  it('ProgressBar tolera un error transitorio de red y completa cuando el job llega a COMPLETED', async () => {
    const onCompleted = vi.fn();
    const onFailed = vi.fn();

    vi.spyOn(globalThis, 'fetch')
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce(
        mockJsonResponse({
          jobId: 'job-123',
          status: 'COMPLETED',
          totalRows: 10,
          processedRows: 10,
          failedRows: 0,
          progressPercentage: 100,
          errors: [],
          createdAt: new Date().toISOString(),
        })
      );

    render(
      <ProgressBar
        jobId="job-123"
        onCompleted={onCompleted}
        onFailed={onFailed}
      />
    );

    expect(
      await screen.findByText(/Conexión inestable\. Reintentando consulta \(1\/3\)/i)
    ).toBeInTheDocument();

    await waitFor(
      () => {
        expect(onCompleted).toHaveBeenCalledWith(
          expect.objectContaining({ status: 'COMPLETED', processedRows: 10 })
        );
      },
      { timeout: 3500 }
    );
    expect(onFailed).not.toHaveBeenCalled();
  });
});

import React, { useEffect, useState } from 'react';
import { BookDto, searchCatalogBooks } from '../../api/wrappedClient';
import { BookCheck, BookOpen, PlusCircle, Search } from 'lucide-react';

interface CatalogTabProps {
  onSelectBook: (book: BookDto) => void;
  onCreateNewBook: (initialQuery: string) => void;
}

export const CatalogTab: React.FC<CatalogTabProps> = ({
  onSelectBook,
  onCreateNewBook,
}) => {
  const [query, setQuery] = useState('');
  const [results, setResults] = useState<BookDto[]>([]);
  const [loading, setLoading] = useState(true);
  const [searchError, setSearchError] = useState<string | null>(null);

  useEffect(() => {
    const trimmed = query.trim();
    let active = true;
    setLoading(true);
    setSearchError(null);

    const delayMs = trimmed.length === 0 ? 0 : 300;
    const timer = setTimeout(async () => {
      try {
        const found = await searchCatalogBooks(trimmed);
        if (active) {
          setResults(found);
        }
      } catch (err) {
        if (active) {
          setResults([]);
          setSearchError(
            err instanceof Error
              ? err.message
              : 'Error consultando el catálogo'
          );
        }
      } finally {
        if (active) {
          setLoading(false);
        }
      }
    }, delayMs);

    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [query]);

  const trimmedQuery = query.trim();

  return (
    <div className="flex flex-col gap-3 px-3 pb-6 pt-3">
      <section className="rounded-[10px] bg-brand-gray-10 p-4 shadow-brand-4">
        <h2 className="font-serif text-[18px] text-brand-success-pressed">
          Catálogo Comunitario
        </h2>
        <p className="mt-1 text-xs text-brand-muted-text">
          Buscá un libro existente para marcarlo como leído o da de alta una
          edición indie manualmente.
        </p>

        <div className="relative mt-3">
          <Search className="absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-brand-muted-text" />
          <input
            type="text"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Buscar por título, autor o ISBN..."
            className="w-full rounded-lg border border-brand-neutral-80 bg-brand-cream py-2.5 pl-9 pr-3 text-sm text-brand-gray-100 placeholder-brand-muted-text focus:border-brand-neutral-90 focus:outline-none"
          />
        </div>

        <button
          type="button"
          onClick={() => onCreateNewBook(trimmedQuery)}
          className="mt-3 flex w-full items-center justify-center gap-2 rounded-[6px] bg-brand-success-pressed py-2.5 text-xs font-bold text-brand-cream transition hover:bg-brand-success-main"
        >
          <PlusCircle className="h-4 w-4" />
          Registrar un libro indie o edición sin ISBN
        </button>
      </section>

      {!loading && !searchError && results.length > 0 && (
        <p className="px-1 text-[11px] font-bold uppercase tracking-wider text-brand-neutral-100">
          {trimmedQuery
            ? `Resultados (${results.length})`
            : `Recientes en el catálogo (${results.length})`}
        </p>
      )}

      {loading && (
        <div className="rounded-[8px] bg-brand-gray-10 p-6 text-center text-xs text-brand-muted-text shadow-brand-2">
          {trimmedQuery
            ? 'Buscando en catálogo comunitario...'
            : 'Cargando catálogo comunitario...'}
        </div>
      )}

      {!loading && searchError && (
        <div className="rounded-[8px] border border-brand-danger-border bg-brand-danger-bg p-4 text-center text-xs text-brand-danger-pressed">
          {searchError}
        </div>
      )}

      {!loading && !searchError && results.length === 0 && (
        <div className="rounded-[8px] border border-dashed border-brand-warning-hover bg-brand-gray-10 p-5 text-center shadow-brand-2">
          <p className="text-xs text-brand-muted-text">
            {trimmedQuery
              ? `No encontramos "${trimmedQuery}" en el catálogo comunitario.`
              : 'Aún no hay libros en el catálogo comunitario.'}
          </p>
          <button
            type="button"
            onClick={() => onCreateNewBook(trimmedQuery)}
            className="mt-3 inline-flex items-center gap-1.5 rounded-[5px] bg-brand-neutral-100 px-4 py-2 text-xs font-bold text-brand-gray-10 hover:bg-brand-success-main"
          >
            <PlusCircle className="h-4 w-4" />
            Dar de alta este libro manualmente
          </button>
        </div>
      )}

      <div className="flex flex-col gap-2.5">
        {results.map((book) => (
          <button
            key={book.id}
            type="button"
            onClick={() => onSelectBook(book)}
            className="group flex w-full items-center gap-3 rounded-[8px] bg-brand-gray-10 p-3 text-left shadow-brand-2 transition hover:ring-1 hover:ring-brand-neutral-90"
          >
            {book.coverUrl ? (
              <img
                src={book.coverUrl}
                alt={book.title}
                className="h-[60px] w-[42px] shrink-0 rounded-[2px] object-cover"
              />
            ) : (
              <div className="flex h-[60px] w-[42px] shrink-0 items-center justify-center rounded-[2px] border border-brand-warning-focus bg-brand-cream text-brand-neutral-90">
                <BookOpen className="h-4 w-4" />
              </div>
            )}

            <div className="min-w-0 flex-1">
              <p className="truncate font-serif text-sm text-brand-gray-100">
                {book.title}
              </p>
              <p className="truncate text-xs text-brand-muted-text">
                {book.author}
                {book.pageCount ? ` · ${book.pageCount} págs.` : ''}
              </p>
              <p className="mt-0.5 font-mono text-[10px] text-brand-neutral-100">
                {book.isbn13}
              </p>
            </div>

            <span className="inline-flex shrink-0 items-center gap-1 rounded-[4px] bg-brand-success-pressed px-2.5 py-1.5 text-[11px] font-bold text-brand-cream transition group-hover:bg-brand-success-main">
              <BookCheck className="h-3.5 w-3.5" />
              Leído
            </span>
          </button>
        ))}
      </div>
    </div>
  );
};

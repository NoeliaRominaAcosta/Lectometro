import React, { useEffect, useState } from 'react';
import { BookDto, searchCatalogBooks } from '../../api/wrappedClient';
import { BookCheck, BookOpen, PlusCircle, Search, X } from 'lucide-react';

interface BookSearchModalProps {
  onClose: () => void;
  onSelectBook: (book: BookDto) => void;
  onCreateNewBook: (initialQuery: string) => void;
}

export const BookSearchModal: React.FC<BookSearchModalProps> = ({
  onClose,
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
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/80 p-4 backdrop-blur-sm">
      <div className="w-full max-w-md rounded-3xl border border-slate-800 bg-slate-900 p-6 shadow-2xl">
        <div className="mb-4 flex items-center justify-between">
          <div>
            <h3 className="text-lg font-bold text-white">
              Catálogo Comunitario
            </h3>
            <p className="text-[11px] text-slate-400">
              Selecciona un libro existente para marcarlo como leído o da de alta uno nuevo.
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            className="rounded-full p-1 text-slate-400 hover:bg-slate-800 hover:text-white"
          >
            <X className="h-5 w-5" />
          </button>
        </div>

        <div className="relative">
          <Search className="absolute left-3.5 top-3 h-4 w-4 text-slate-400" />
          <input
            type="text"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Buscar por título, autor o ISBN..."
            className="w-full rounded-xl border border-slate-700 bg-slate-950 py-2.5 pl-10 pr-4 text-sm text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
          />
        </div>

        {!loading && !searchError && results.length > 0 && (
          <p className="mt-3 text-[11px] font-semibold uppercase tracking-wider text-slate-500">
            {trimmedQuery
              ? `Resultados (${results.length})`
              : `Recientes en el catálogo (${results.length})`}
          </p>
        )}

        <div className="mt-2 max-h-64 space-y-2 overflow-y-auto">
          {loading && (
            <p className="py-4 text-center text-xs text-slate-400">
              {trimmedQuery
                ? 'Buscando en catálogo comunitario...'
                : 'Cargando catálogo comunitario...'}
            </p>
          )}

          {!loading && searchError && (
            <div className="rounded-xl border border-rose-500/30 bg-rose-950/30 p-3 text-center text-xs text-rose-300">
              {searchError}
            </div>
          )}

          {!loading && !searchError && results.length === 0 && (
            <div className="rounded-2xl border border-dashed border-slate-800 p-5 text-center">
              <p className="text-xs text-slate-400">
                {trimmedQuery
                  ? `No encontramos "${trimmedQuery}" en el catálogo comunitario.`
                  : 'Aún no hay libros en el catálogo comunitario.'}
              </p>
              <button
                type="button"
                onClick={() => onCreateNewBook(trimmedQuery)}
                className="mt-3 inline-flex items-center gap-1.5 rounded-xl bg-indigo-600 px-4 py-2 text-xs font-semibold text-white hover:bg-indigo-500"
              >
                <PlusCircle className="h-4 w-4" />
                Dar de alta este libro manualmente
              </button>
            </div>
          )}

          {results.map((book) => (
            <button
              key={book.id}
              type="button"
              onClick={() => onSelectBook(book)}
              className="group flex w-full items-center gap-3 rounded-xl border border-slate-800 bg-slate-950/60 p-3 text-left transition hover:border-indigo-500/60 hover:bg-slate-950"
            >
              {book.coverUrl ? (
                <img
                  src={book.coverUrl}
                  alt={book.title}
                  className="h-12 w-9 shrink-0 rounded object-cover"
                />
              ) : (
                <div className="flex h-12 w-9 shrink-0 items-center justify-center rounded bg-slate-800 text-slate-400">
                  <BookOpen className="h-4 w-4" />
                </div>
              )}
              <div className="min-w-0 flex-1">
                <p className="truncate text-sm font-semibold text-white group-hover:text-indigo-200">
                  {book.title}
                </p>
                <p className="truncate text-xs text-slate-400">
                  {book.author}
                  {book.pageCount ? ` · ${book.pageCount} págs.` : ''} ·{' '}
                  <span className="font-mono text-[10px] text-indigo-400">
                    {book.isbn13}
                  </span>
                </p>
              </div>
              <span className="inline-flex shrink-0 items-center gap-1 rounded-lg bg-indigo-500/15 px-2.5 py-1 text-[11px] font-semibold text-indigo-300 ring-1 ring-indigo-500/30 transition group-hover:bg-indigo-600 group-hover:text-white">
                <BookCheck className="h-3.5 w-3.5" />
                Leído
              </span>
            </button>
          ))}
        </div>

        <div className="mt-4 border-t border-slate-800 pt-4">
          <button
            type="button"
            onClick={() => onCreateNewBook(trimmedQuery)}
            className="flex w-full items-center justify-center gap-2 rounded-xl border border-indigo-500/40 bg-indigo-950/30 py-2.5 text-xs font-semibold text-indigo-300 hover:bg-indigo-950/60"
          >
            <PlusCircle className="h-4 w-4" />
            Registrar un libro indie o edición sin ISBN
          </button>
        </div>
      </div>
    </div>
  );
};

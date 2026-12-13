import React, { useEffect, useState } from 'react';
import { BookDto, searchCatalogBooks } from '../../api/wrappedClient';
import { BookOpen, PlusCircle, Search, X } from 'lucide-react';

interface BookSearchModalProps {
  onClose: () => void;
  onCreateNewBook: (initialQuery: string) => void;
}

export const BookSearchModal: React.FC<BookSearchModalProps> = ({
  onClose,
  onCreateNewBook,
}) => {
  const [query, setQuery] = useState('');
  const [results, setResults] = useState<BookDto[]>([]);
  const [loading, setLoading] = useState(false);
  const [searchError, setSearchError] = useState<string | null>(null);

  useEffect(() => {
    const trimmed = query.trim();
    if (trimmed.length < 2) {
      setResults([]);
      setSearchError(null);
      return;
    }

    let active = true;
    setLoading(true);
    setSearchError(null);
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
    }, 300);

    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [query]);

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/80 p-4 backdrop-blur-sm">
      <div className="w-full max-w-md rounded-3xl border border-slate-800 bg-slate-900 p-6 shadow-2xl">
        <div className="mb-4 flex items-center justify-between">
          <h3 className="text-lg font-bold text-white">
            Catálogo Comunitario
          </h3>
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

        <div className="mt-4 max-h-64 space-y-2 overflow-y-auto">
          {loading && (
            <p className="py-4 text-center text-xs text-slate-400">
              Buscando en catálogo local...
            </p>
          )}

          {!loading && searchError && (
            <div className="rounded-xl border border-rose-500/30 bg-rose-950/30 p-3 text-center text-xs text-rose-300">
              {searchError}
            </div>
          )}

          {!loading && !searchError && results.length === 0 && query.trim().length >= 2 && (
            <div className="rounded-2xl border border-dashed border-slate-800 p-5 text-center">
              <p className="text-xs text-slate-400">
                No encontramos &ldquo;{query}&rdquo; en el catálogo local.
              </p>
              <button
                type="button"
                onClick={() => onCreateNewBook(query)}
                className="mt-3 inline-flex items-center gap-1.5 rounded-xl bg-indigo-600 px-4 py-2 text-xs font-semibold text-white hover:bg-indigo-500"
              >
                <PlusCircle className="h-4 w-4" />
                Dar de alta este libro manualmente
              </button>
            </div>
          )}

          {results.map((book) => (
            <div
              key={book.id}
              className="flex items-center gap-3 rounded-xl border border-slate-800 bg-slate-950/60 p-3"
            >
              {book.coverUrl ? (
                <img
                  src={book.coverUrl}
                  alt={book.title}
                  className="h-12 w-9 rounded object-cover"
                />
              ) : (
                <div className="flex h-12 w-9 items-center justify-center rounded bg-slate-800 text-slate-400">
                  <BookOpen className="h-4 w-4" />
                </div>
              )}
              <div className="min-w-0 flex-1">
                <p className="truncate text-sm font-semibold text-white">
                  {book.title}
                </p>
                <p className="truncate text-xs text-slate-400">
                  {book.author} ·{' '}
                  <span className="font-mono text-[10px] text-indigo-400">
                    {book.isbn13}
                  </span>
                </p>
              </div>
              <span className="rounded-md bg-slate-800 px-2 py-0.5 text-[10px] font-semibold text-slate-300">
                {book.source}
              </span>
            </div>
          ))}
        </div>

        <div className="mt-4 border-t border-slate-800 pt-4">
          <button
            type="button"
            onClick={() => onCreateNewBook(query)}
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

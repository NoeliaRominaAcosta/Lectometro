import React, { useEffect, useMemo, useState } from 'react';
import { CsvDropzone } from './components/uploader/CsvDropzone';
import { StoryDeck } from './components/stories/StoryDeck';
import { BookSearchModal } from './components/catalog/BookSearchModal';
import { ManualBookForm } from './components/catalog/ManualBookForm';
import {
  BookDto,
  ensureGuestSession,
  getOrCreateAnonymousUserId,
} from './api/wrappedClient';
import { BookOpen, Library, PlusCircle, Sparkles } from 'lucide-react';

export const App: React.FC = () => {
  const currentYear = useMemo(() => new Date().getFullYear(), []);
  const [selectedYear, setSelectedYear] = useState<number>(currentYear);
  const [viewMode, setViewMode] = useState<'HOME' | 'WRAPPED'>('HOME');
  const [showSearchModal, setShowSearchModal] = useState(false);
  const [manualTitleSeed, setManualTitleSeed] = useState<string | null>(null);
  const [selectedCatalogBook, setSelectedCatalogBook] = useState<BookDto | null>(
    null
  );
  const [wrappedRefreshKey, setWrappedRefreshKey] = useState(0);
  const [guestId, setGuestId] = useState<string>(() =>
    getOrCreateAnonymousUserId()
  );

  // Detectar si el visitante entró mediante un enlace público /share/{shareToken}
  const sharedTokenFromUrl = useMemo(() => {
    const path = window.location.pathname;
    if (path.startsWith('/share/')) {
      return path.replace('/share/', '').trim();
    }
    return undefined;
  }, []);

  // Bootstrap de sesión anónima firmada (JWT HS256) al iniciar fuera de vista compartida
  useEffect(() => {
    if (sharedTokenFromUrl) return;
    let active = true;
    ensureGuestSession().then((session) => {
      if (active && session?.userId) {
        setGuestId(session.userId);
      }
    });
    return () => {
      active = false;
    };
  }, [sharedTokenFromUrl]);

  const yearOptions = useMemo(() => {
    const baseYears = Array.from({ length: 6 }, (_, i) => currentYear - i);
    if (!baseYears.includes(selectedYear)) {
      return [...baseYears, selectedYear].sort((a, b) => b - a);
    }
    return baseYears;
  }, [currentYear, selectedYear]);

  if (sharedTokenFromUrl) {
    return (
      <main className="flex min-h-screen flex-col items-center justify-center bg-slate-950 p-4">
        <StoryDeck year={selectedYear} shareToken={sharedTokenFromUrl} />
      </main>
    );
  }

  return (
    <div className="min-h-screen bg-slate-950 text-slate-100">
      {/* Header */}
      <header className="border-b border-slate-900 bg-slate-950/80 backdrop-blur">
        <div className="mx-auto flex max-w-4xl items-center justify-between px-4 py-4">
          <div className="flex items-center gap-2.5">
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-gradient-to-br from-indigo-500 to-purple-600 text-white shadow">
              <BookOpen className="h-5 w-5" />
            </div>
            <div>
              <h1 className="text-base font-extrabold tracking-tight text-white">
                Lectómetro
              </h1>
              <p className="text-[11px] text-slate-400">
                Reading Wrapped · Guest Session {guestId.slice(0, 8)}
              </p>
            </div>
          </div>

          <div className="flex items-center gap-2">
            <select
              value={selectedYear}
              onChange={(e) => setSelectedYear(Number(e.target.value))}
              className="rounded-xl border border-slate-800 bg-slate-900 px-3 py-1.5 text-xs font-semibold text-slate-200"
            >
              {yearOptions.map((y) => (
                <option key={y} value={y}>
                  Año {y}
                </option>
              ))}
            </select>

            <button
              type="button"
              onClick={() => setShowSearchModal(true)}
              className="inline-flex items-center gap-1.5 rounded-xl border border-slate-800 bg-slate-900 px-3 py-1.5 text-xs font-semibold text-slate-200 hover:bg-slate-800"
            >
              <Library className="h-3.5 w-3.5 text-indigo-400" />
              Catálogo
            </button>

            <button
              type="button"
              onClick={() =>
                setViewMode(viewMode === 'HOME' ? 'WRAPPED' : 'HOME')
              }
              className="inline-flex items-center gap-1.5 rounded-xl bg-indigo-600 px-3.5 py-1.5 text-xs font-bold text-white shadow hover:bg-indigo-500"
            >
              <Sparkles className="h-3.5 w-3.5" />
              {viewMode === 'HOME' ? 'Ver Wrapped' : 'Importar CSV'}
            </button>
          </div>
        </div>
      </header>

      {/* Main Content */}
      <main className="mx-auto max-w-4xl px-4 py-10">
        {viewMode === 'HOME' ? (
          <div className="space-y-8">
            <div className="mx-auto max-w-lg text-center">
              <span className="inline-flex items-center gap-1.5 rounded-full bg-indigo-500/10 px-3 py-1 text-xs font-semibold text-indigo-400 ring-1 ring-indigo-500/20">
                <Sparkles className="h-3.5 w-3.5" />
                Arquitectura Event-Driven · Claim Check + SQS + Resilience4j
              </span>
              <h2 className="mt-4 text-3xl font-black tracking-tight text-white sm:text-4xl">
                Descubre tu personalidad lectora del {selectedYear}
              </h2>
              <p className="mt-2 text-sm text-slate-400">
                Importa tu archivo CSV de Goodreads o The StoryGraph, o registra
                tus lecturas indie manualmente en el catálogo comunitario.
              </p>
            </div>

            <CsvDropzone onOpenWrapped={() => setViewMode('WRAPPED')} />

            <div className="mx-auto flex max-w-md items-center justify-between rounded-2xl border border-slate-800/80 bg-slate-900/40 px-4 py-3">
              <div className="text-xs text-slate-400">
                ¿Leíste un fanzine o edición local que no está en Goodreads?
              </div>
              <button
                type="button"
                onClick={() => setManualTitleSeed('')}
                className="inline-flex shrink-0 items-center gap-1 text-xs font-bold text-indigo-400 hover:text-indigo-300"
              >
                <PlusCircle className="h-3.5 w-3.5" />
                Alta Manual
              </button>
            </div>
          </div>
        ) : (
          <StoryDeck
            year={selectedYear}
            refreshKey={wrappedRefreshKey}
            onClose={() => setViewMode('HOME')}
          />
        )}
      </main>

      {/* Modales del Catálogo Comunitario */}
      {showSearchModal && (
        <BookSearchModal
          onClose={() => setShowSearchModal(false)}
          onSelectBook={(book) => {
            setShowSearchModal(false);
            setSelectedCatalogBook(book);
            setManualTitleSeed(null);
          }}
          onCreateNewBook={(seed) => {
            setShowSearchModal(false);
            setSelectedCatalogBook(null);
            setManualTitleSeed(seed);
          }}
        />
      )}

      {(manualTitleSeed !== null || selectedCatalogBook !== null) && (
        <ManualBookForm
          initialTitle={manualTitleSeed ?? ''}
          initialBook={selectedCatalogBook}
          defaultYear={selectedYear}
          onClose={() => {
            setManualTitleSeed(null);
            setSelectedCatalogBook(null);
          }}
          onCreated={(_book, markedAsRead, readYear) => {
            setManualTitleSeed(null);
            setSelectedCatalogBook(null);
            if (markedAsRead) {
              if (readYear) {
                setSelectedYear(readYear);
              }
              setWrappedRefreshKey((prev) => prev + 1);
              setViewMode('WRAPPED');
            }
          }}
        />
      )}
    </div>
  );
};

export default App;

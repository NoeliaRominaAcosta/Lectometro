import React, { useState } from 'react';
import { WrappedPayload } from '../../api/wrappedClient';
import { BookOpen, Flame, Star, Zap } from 'lucide-react';

interface SlideSummaryProps {
  data: WrappedPayload;
}

export const SlideSummary: React.FC<SlideSummaryProps> = ({ data }) => {
  const { summary, year } = data;
  const [longestImgFailed, setLongestImgFailed] = useState(false);
  const [shortestImgFailed, setShortestImgFailed] = useState(false);

  return (
    <div className="flex h-full flex-col justify-between p-6">
      <div>
        <span className="inline-block rounded-full bg-indigo-500/20 px-3 py-1 text-xs font-bold uppercase tracking-wider text-indigo-300">
          Reading Wrapped {year}
        </span>
        <h2 className="mt-3 text-3xl font-extrabold tracking-tight text-white">
          Tu año en páginas
        </h2>
        <p className="mt-1 text-xs text-slate-400">
          Cada libro fue un universo distinto. Aquí están tus números.
        </p>
      </div>

      {/* Métricas principales */}
      <div className="my-4 grid grid-cols-2 gap-3">
        <div className="rounded-2xl border border-slate-800 bg-slate-900/80 p-4">
          <BookOpen className="mb-2 h-5 w-5 text-indigo-400" />
          <div className="text-3xl font-black text-white">
            {summary.totalBooks}
          </div>
          <div className="text-xs text-slate-400">Libros leídos</div>
        </div>

        <div className="rounded-2xl border border-slate-800 bg-slate-900/80 p-4">
          <Flame className="mb-2 h-5 w-5 text-amber-400" />
          <div className="text-3xl font-black text-white">
            {summary.totalPages.toLocaleString()}
          </div>
          <div className="text-xs text-slate-400">Páginas devoradas</div>
        </div>

        <div className="rounded-2xl border border-slate-800 bg-slate-900/80 p-4">
          <Zap className="mb-2 h-5 w-5 text-emerald-400" />
          <div className="text-2xl font-bold text-white">
            {summary.averagePagesPerDay}
          </div>
          <div className="text-xs text-slate-400">Páginas / día</div>
        </div>

        <div className="rounded-2xl border border-slate-800 bg-slate-900/80 p-4">
          <Star className="mb-2 h-5 w-5 text-yellow-400" />
          <div className="text-2xl font-bold text-white">
            {summary.averageRatingGiven > 0
              ? `${summary.averageRatingGiven} ★`
              : 'S/C'}
          </div>
          <div className="text-xs text-slate-400">Rating promedio</div>
        </div>
      </div>

      {/* Comparativa extremos: Libro más largo vs más corto */}
      <div className="space-y-2.5">
        {summary.longestBook && (
          <div className="flex items-center gap-3 rounded-2xl border border-indigo-500/30 bg-indigo-950/30 p-3">
            {summary.longestBook.coverUrl && !longestImgFailed ? (
              <img
                src={summary.longestBook.coverUrl}
                alt={summary.longestBook.title}
                crossOrigin="anonymous"
                onError={() => setLongestImgFailed(true)}
                className="h-14 w-10 rounded-lg object-cover shadow"
              />
            ) : (
              <div className="flex h-14 w-10 items-center justify-center rounded-lg bg-indigo-900 text-xs font-bold text-indigo-300">
                MAX
              </div>
            )}
            <div className="min-w-0 flex-1">
              <span className="text-[10px] font-bold uppercase tracking-wider text-indigo-400">
                El Gigante del Año ({summary.longestBook.pages} págs.)
              </span>
              <p className="truncate text-sm font-bold text-white">
                {summary.longestBook.title}
              </p>
              <p className="truncate text-xs text-slate-400">
                {summary.longestBook.author}
              </p>
            </div>
          </div>
        )}

        {summary.shortestBook && (
          <div className="flex items-center gap-3 rounded-2xl border border-slate-800 bg-slate-900/70 p-3">
            {summary.shortestBook.coverUrl && !shortestImgFailed ? (
              <img
                src={summary.shortestBook.coverUrl}
                alt={summary.shortestBook.title}
                crossOrigin="anonymous"
                onError={() => setShortestImgFailed(true)}
                className="h-14 w-10 rounded-lg object-cover shadow"
              />
            ) : (
              <div className="flex h-14 w-10 items-center justify-center rounded-lg bg-slate-800 text-xs font-bold text-slate-300">
                MIN
              </div>
            )}
            <div className="min-w-0 flex-1">
              <span className="text-[10px] font-bold uppercase tracking-wider text-emerald-400">
                Lectura Relámpago ({summary.shortestBook.pages} págs.)
              </span>
              <p className="truncate text-sm font-bold text-white">
                {summary.shortestBook.title}
              </p>
              <p className="truncate text-xs text-slate-400">
                {summary.shortestBook.author}
              </p>
            </div>
          </div>
        )}
      </div>
    </div>
  );
};

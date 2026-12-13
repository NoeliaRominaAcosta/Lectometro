import React from 'react';
import { WrappedPayload } from '../../api/wrappedClient';
import { Calendar, Compass, Feather } from 'lucide-react';

interface SlideGenresProps {
  data: WrappedPayload;
}

const MONTH_LABELS = ['E', 'F', 'M', 'A', 'M', 'J', 'J', 'A', 'S', 'O', 'N', 'D'];

const MONTH_NAMES_ES = [
  'Enero',
  'Febrero',
  'Marzo',
  'Abril',
  'Mayo',
  'Junio',
  'Julio',
  'Agosto',
  'Septiembre',
  'Octubre',
  'Noviembre',
  'Diciembre',
];

const MONTH_ENUM_TO_ES: Record<string, string> = {
  JANUARY: 'Enero',
  FEBRUARY: 'Febrero',
  MARCH: 'Marzo',
  APRIL: 'Abril',
  MAY: 'Mayo',
  JUNE: 'Junio',
  JULY: 'Julio',
  AUGUST: 'Agosto',
  SEPTEMBER: 'Septiembre',
  OCTOBER: 'Octubre',
  NOVEMBER: 'Noviembre',
  DECEMBER: 'Diciembre',
};

function localizeMonthName(month: string): string {
  if (!month) return '—';
  return MONTH_ENUM_TO_ES[month.trim().toUpperCase()] ?? month;
}

export const SlideGenres: React.FC<SlideGenresProps> = ({ data }) => {
  const { seasonality, preferences } = data;
  const maxMonthVal = Math.max(...seasonality.booksPerMonth, 1);

  return (
    <div className="flex h-full flex-col justify-between p-6">
      <div>
        <span className="inline-block rounded-full bg-purple-500/20 px-3 py-1 text-xs font-bold uppercase tracking-wider text-purple-300">
          Ritmo &amp; Obsesiones
        </span>
        <h2 className="mt-2 text-2xl font-extrabold text-white">
          Tu ADN Literario
        </h2>
      </div>

      {/* Estacionalidad y Racha */}
      <div className="rounded-2xl border border-slate-800 bg-slate-900/80 p-4">
        <div className="mb-3 flex items-center justify-between">
          <div className="flex items-center gap-1.5 text-xs font-semibold text-slate-300">
            <Calendar className="h-4 w-4 text-purple-400" />
            <span>Mes pico: {localizeMonthName(seasonality.topMonth)}</span>
          </div>
          <span className="rounded-full bg-emerald-500/20 px-2.5 py-0.5 text-[11px] font-bold text-emerald-300">
            Racha: {seasonality.longestStreakMonths} meses
          </span>
        </div>

        <div className="flex h-24 items-end justify-between gap-1.5 pt-2">
          {seasonality.booksPerMonth.map((count, idx) => {
            const heightPct =
              count > 0 ? Math.max(14, Math.round((count / maxMonthVal) * 100)) : 8;
            const monthLabel = MONTH_NAMES_ES[idx] ?? MONTH_LABELS[idx];
            return (
              <div
                key={idx}
                className="flex h-full flex-1 flex-col items-center gap-1"
              >
                <div className="flex w-full flex-1 items-end">
                  <div
                    className={`w-full rounded-t-md transition-all ${
                      count > 0
                        ? 'bg-gradient-to-t from-indigo-600 to-purple-400'
                        : 'bg-slate-800'
                    }`}
                    style={{ height: `${heightPct}%` }}
                    title={`${monthLabel}: ${count} ${count === 1 ? 'libro' : 'libros'}`}
                  />
                </div>
                <span className="text-[10px] font-medium text-slate-400">
                  {MONTH_LABELS[idx]}
                </span>
              </div>
            );
          })}
        </div>
      </div>

      {/* Top Géneros */}
      <div className="space-y-2">
        <div className="flex items-center gap-1.5 text-xs font-bold uppercase tracking-wider text-slate-400">
          <Compass className="h-3.5 w-3.5 text-indigo-400" />
          <span>Top Géneros</span>
        </div>
        {preferences.topGenres.slice(0, 3).map((g, idx) => (
          <div key={idx} className="space-y-1">
            <div className="flex justify-between text-xs">
              <span className="font-semibold text-slate-200">{g.genre}</span>
              <span className="text-slate-400">
                {g.count} libros ({g.percentage}%)
              </span>
            </div>
            <div className="h-2 w-full overflow-hidden rounded-full bg-slate-800">
              <div
                className="h-full rounded-full bg-gradient-to-r from-indigo-500 to-pink-500"
                style={{ width: `${Math.min(100, g.percentage)}%` }}
              />
            </div>
          </div>
        ))}
      </div>

      {/* Top Autores */}
      <div className="space-y-2">
        <div className="flex items-center gap-1.5 text-xs font-bold uppercase tracking-wider text-slate-400">
          <Feather className="h-3.5 w-3.5 text-pink-400" />
          <span>Autores Más Leídos</span>
        </div>
        <div className="space-y-1.5">
          {preferences.topAuthors.slice(0, 3).map((a, idx) => (
            <div
              key={idx}
              className="flex items-center justify-between rounded-xl border border-slate-800/80 bg-slate-900/60 px-3 py-2 text-xs"
            >
              <span className="font-semibold text-white">
                #{idx + 1} {a.author}
              </span>
              <span className="text-slate-400">
                {a.booksRead} libros · {a.totalPages} págs.
              </span>
            </div>
          ))}
        </div>
      </div>
    </div>
  );
};

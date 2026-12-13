import React from 'react';
import { PlusCircle, Sparkles } from 'lucide-react';
import { CsvDropzone } from '../uploader/CsvDropzone';
import { StoryDeck } from '../stories/StoryDeck';

interface WrappedTabProps {
  selectedYear: number;
  wrappedMode: 'IMPORT' | 'DECK';
  onChangeMode: (mode: 'IMPORT' | 'DECK') => void;
  wrappedRefreshKey: number;
  onOpenManualForm: () => void;
}

export const WrappedTab: React.FC<WrappedTabProps> = ({
  selectedYear,
  wrappedMode,
  onChangeMode,
  wrappedRefreshKey,
  onOpenManualForm,
}) => {
  return (
    <div className="flex flex-col gap-4 px-3 pb-6 pt-3">
      {/* Barra superior con año actual y toggle Wrapped / Importar */}
      <div className="flex items-center justify-between gap-2 rounded-[8px] bg-brand-gray-10 px-3 py-2.5 shadow-brand-2">
        <span className="inline-flex items-center rounded-full px-3 py-1 text-brand-success-pressed">
          Lecturas {selectedYear}
        </span>

        <button
          type="button"
          onClick={() =>
            onChangeMode(wrappedMode === 'IMPORT' ? 'DECK' : 'IMPORT')
          }
          className="inline-flex items-center gap-1.5 rounded-[5px] bg-brand-warning-main px-3 py-1.5 text-xs font-bold text-brand-success-pressed shadow-brand-2 transition hover:bg-brand-warning-hover hover:text-brand-gray-10"
        >
          <Sparkles className="h-3.5 w-3.5" />
          {wrappedMode === 'IMPORT' ? 'Ver Wrapped' : 'Importar CSV'}
        </button>
      </div>

      {wrappedMode === 'IMPORT' ? (
        <div className="flex flex-col gap-4 rounded-[12px] bg-brand-neutral-90 px-4 py-5 text-brand-gray-10 shadow-brand-6">
          <div className="text-center">
            <h2 className="font-serif text-xl font-bold tracking-tight text-brand-gray-10">
              Descubre tu personalidad lectora del {selectedYear}
            </h2>
            <p className="mt-2 text-xs leading-relaxed text-brand-warning-bg">
              Importa tu archivo CSV de Goodreads o The StoryGraph, o registra
              tus lecturas indie manualmente en el catálogo comunitario.
            </p>
          </div>

          <CsvDropzone onOpenWrapped={() => onChangeMode('DECK')} />

          <div className="flex items-center justify-between gap-3 rounded-2xl border border-brand-neutral-80/70 bg-brand-success-main/30 px-3.5 py-3">
            <div className="text-xs text-brand-warning-bg">
              ¿Leíste un fanzine o edición local que no está en Goodreads?
            </div>
            <button
              type="button"
              onClick={onOpenManualForm}
              className="inline-flex shrink-0 items-center gap-1 rounded-lg bg-brand-warning-main px-2.5 py-1.5 text-xs font-bold text-brand-success-pressed transition hover:bg-brand-warning-hover hover:text-brand-gray-10"
            >
              <PlusCircle className="h-3.5 w-3.5" />
              Alta Manual
            </button>
          </div>
        </div>
      ) : (
        <div className="rounded-[12px] bg-brand-neutral-90 p-3 text-brand-gray-10 shadow-brand-6">
          <StoryDeck
            year={selectedYear}
            refreshKey={wrappedRefreshKey}
            onClose={() => onChangeMode('IMPORT')}
          />
        </div>
      )}
    </div>
  );
};

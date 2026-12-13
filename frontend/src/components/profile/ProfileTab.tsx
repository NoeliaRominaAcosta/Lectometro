import React from 'react';
import { BookOpen, Library, Sparkles } from 'lucide-react';

interface ProfileTabProps {
  guestId: string;
  selectedYear: number;
  onGoToWrapped: () => void;
  onGoToCatalog: () => void;
}

export const ProfileTab: React.FC<ProfileTabProps> = ({
  guestId,
  selectedYear,
  onGoToWrapped,
  onGoToCatalog,
}) => {
  return (
    <div className="flex flex-col gap-3 px-3 pb-6 pt-3">
      <section className="flex items-center gap-3.5 rounded-[10px] bg-brand-gray-10 p-4 shadow-brand-4">
        <div
          aria-hidden="true"
          className="h-[56px] w-[56px] shrink-0 rounded-full border border-brand-neutral-80 bg-brand-gray-10"
        />
        <div className="min-w-0">
          <h2 className="font-serif text-[18px] text-brand-success-pressed">
            Lector Invitado
          </h2>
          <p className="mt-0.5 truncate font-mono text-xs text-brand-muted-text">
            Guest Session · {guestId.slice(0, 8)}
          </p>
        </div>
      </section>

      <section className="flex flex-col gap-2 rounded-[10px] bg-brand-gray-10 p-4 shadow-brand-4">
        <h3 className="text-xs font-bold uppercase tracking-wider text-brand-neutral-100">
          Accesos rápidos
        </h3>

        <button
          type="button"
          onClick={onGoToWrapped}
          className="flex items-center justify-between rounded-[6px] bg-brand-cream px-3.5 py-3 text-left transition hover:bg-brand-warning-focus"
        >
          <span className="flex items-center gap-2.5 text-sm font-bold text-brand-success-pressed">
            <Sparkles className="h-4 w-4 text-brand-neutral-100" />
            Reading Wrapped {selectedYear}
          </span>
          <BookOpen className="h-4 w-4 text-brand-muted-text" />
        </button>

        <button
          type="button"
          onClick={onGoToCatalog}
          className="flex items-center justify-between rounded-[6px] bg-brand-cream px-3.5 py-3 text-left transition hover:bg-brand-warning-focus"
        >
          <span className="flex items-center gap-2.5 text-sm font-bold text-brand-success-pressed">
            <Library className="h-4 w-4 text-brand-neutral-100" />
            Explorar Catálogo Comunitario
          </span>
        </button>
      </section>
    </div>
  );
};

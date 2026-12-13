import React, { useState } from 'react';
import { generateShareLink, WrappedPayload } from '../../api/wrappedClient';
import { Award, Check, Copy, Share2, Sparkles } from 'lucide-react';

interface SlideArchetypeProps {
  data: WrappedPayload;
  isSharedView?: boolean;
  onExportImage: (shareUrl: string) => Promise<void>;
}

export const SlideArchetype: React.FC<SlideArchetypeProps> = ({
  data,
  isSharedView = false,
  onExportImage,
}) => {
  const { archetype, summary, preferences, year } = data;
  const [copied, setCopied] = useState(false);
  const [sharing, setSharing] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);

  const buildPublicShareUrl = () =>
    `${window.location.origin}/share/${data.shareToken}`;

  const resolveShareUrl = async (): Promise<string> => {
    // En vista pública (/share/{token}) somos visitantes externos: reutilizamos el enlace directamente
    // sin invocar POST /api/v1/wrapped/{year}/share (que devolvería 404 para el visitante).
    if (isSharedView) {
      return buildPublicShareUrl();
    }
    try {
      const { shareUrl } = await generateShareLink(year);
      return shareUrl;
    } catch {
      return buildPublicShareUrl();
    }
  };

  const handleCopyPublicLink = async (e: React.MouseEvent) => {
    e.stopPropagation();
    setActionError(null);
    const shareUrl = await resolveShareUrl();
    try {
      await navigator.clipboard.writeText(shareUrl);
      setCopied(true);
      setTimeout(() => setCopied(false), 2500);
    } catch {
      setActionError('No se pudo copiar al portapapeles en este navegador.');
    }
  };

  const handleShareStoryImage = async (e: React.MouseEvent) => {
    e.stopPropagation();
    setActionError(null);
    setSharing(true);
    try {
      const shareUrl = await resolveShareUrl();
      await onExportImage(shareUrl);
    } catch {
      setActionError('No se pudo generar la tarjeta para compartir.');
    } finally {
      setSharing(false);
    }
  };

  return (
    <div className="flex h-full flex-col justify-between p-6">
      <div className="text-center">
        <span className="inline-flex items-center gap-1.5 rounded-full bg-amber-500/20 px-3 py-1 text-xs font-bold uppercase tracking-wider text-amber-300">
          <Award className="h-3.5 w-3.5" />
          Arquetipo Lector {year}
        </span>
      </div>

      {/* Tarjeta Coleccionable del Arquetipo */}
      <div className="my-auto rounded-3xl border border-indigo-500/40 bg-gradient-to-b from-indigo-950/80 via-slate-900 to-slate-950 p-6 text-center shadow-2xl">
        <div className="mx-auto mb-3 flex h-16 w-16 items-center justify-center rounded-2xl bg-indigo-500/20 text-indigo-300 ring-1 ring-indigo-400/40">
          <Award className="h-9 w-9" />
        </div>
        <div className="font-mono text-[11px] uppercase tracking-widest text-indigo-400">
          {archetype.code}
        </div>
        <h3 className="mt-1 text-2xl font-black text-white">
          {archetype.title}
        </h3>
        <p className="mt-2 text-xs leading-relaxed text-slate-300">
          {archetype.description}
        </p>

        <div className="mt-5 grid grid-cols-3 gap-2 border-t border-slate-800 pt-4 text-center">
          <div>
            <div className="text-lg font-extrabold text-white">
              {summary.totalBooks}
            </div>
            <div className="text-[10px] uppercase text-slate-400">Libros</div>
          </div>
          <div>
            <div className="text-lg font-extrabold text-white">
              {summary.totalPages.toLocaleString()}
            </div>
            <div className="text-[10px] uppercase text-slate-400">Páginas</div>
          </div>
          <div>
            <div className="truncate text-xs font-bold text-indigo-300">
              {preferences.topGenres[0]?.genre || 'Ficción'}
            </div>
            <div className="text-[10px] uppercase text-slate-400">Top Género</div>
          </div>
        </div>
      </div>

      {/* Acciones de Compartición */}
      <div className="space-y-2">
        {actionError && (
          <p className="text-center text-[11px] text-rose-300">{actionError}</p>
        )}

        <button
          type="button"
          onClick={handleShareStoryImage}
          disabled={sharing}
          className="flex w-full items-center justify-center gap-2 rounded-2xl bg-gradient-to-r from-indigo-600 to-purple-600 py-3 text-sm font-bold text-white shadow-lg transition hover:from-indigo-500 hover:to-purple-500 disabled:opacity-50"
        >
          <Share2 className="h-4 w-4" />
          {sharing ? 'Generando tarjeta PNG...' : 'Compartir Tarjeta para Stories'}
        </button>

        <button
          type="button"
          onClick={handleCopyPublicLink}
          className="flex w-full items-center justify-center gap-2 rounded-2xl border border-slate-700 bg-slate-900/90 py-2.5 text-xs font-semibold text-slate-200 transition hover:bg-slate-800"
        >
          {copied ? (
            <>
              <Check className="h-4 w-4 text-emerald-400" />
              <span className="text-emerald-300">
                ¡Enlace público copiado al portapapeles!
              </span>
            </>
          ) : (
            <>
              <Copy className="h-4 w-4 text-slate-400" />
              <span>Copiar enlace público (/share/{data.shareToken})</span>
            </>
          )}
        </button>

        {isSharedView && (
          <a
            href="/"
            onClick={(e) => e.stopPropagation()}
            className="flex w-full items-center justify-center gap-1.5 rounded-2xl border border-indigo-500/40 bg-indigo-950/50 py-2.5 text-xs font-bold text-indigo-300 transition hover:bg-indigo-950/80"
          >
            <Sparkles className="h-3.5 w-3.5" />
            Crea tu propio Reading Wrapped
          </a>
        )}
      </div>
    </div>
  );
};

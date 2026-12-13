import React, { useEffect, useReducer, useRef, useState } from 'react';
import { AnimatePresence, motion, PanInfo } from 'framer-motion';
import {
  fetchSharedWrapped,
  fetchWrappedByYear,
  WrappedPayload,
} from '../../api/wrappedClient';
import { SlideSummary } from './SlideSummary';
import { SlideGenres } from './SlideGenres';
import { SlideArchetype } from './SlideArchetype';
import { captureAndShareCard } from '../../utils/shareCard';
import { ChevronLeft, ChevronRight, Loader2, Pause, X } from 'lucide-react';

const TOTAL_SLIDES = 3;
const SLIDE_DURATION_MS = 8000;
const TAP_MAX_DURATION_MS = 220;
const TAP_MAX_MOVEMENT_PX = 12;
const SWIPE_OFFSET_THRESHOLD_PX = 50;
const SWIPE_VELOCITY_THRESHOLD = 300;

function isInteractiveTarget(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  return Boolean(
    target.closest('button, a, input, select, textarea, [data-no-story-tap]')
  );
}

export type DeckState =
  | { phase: 'LOADING_DATA' }
  | { phase: 'PLAYING_SLIDE'; data: WrappedPayload; slideIndex: number }
  | { phase: 'PAUSED_BY_HOLD'; data: WrappedPayload; slideIndex: number }
  | { phase: 'GENERATING_SHARE_IMAGE'; data: WrappedPayload; slideIndex: number }
  | { phase: 'FINISHED_DECK'; data: WrappedPayload; slideIndex: number }
  | { phase: 'ERROR'; message: string };

export type DeckAction =
  | { type: 'START_LOADING' }
  | { type: 'LOADED'; data: WrappedPayload }
  | { type: 'REFRESH_DATA'; data: WrappedPayload }
  | { type: 'NEXT_SLIDE' }
  | { type: 'PREV_SLIDE' }
  | { type: 'PAUSE' }
  | { type: 'RESUME' }
  | { type: 'START_EXPORT' }
  | { type: 'FINISH_EXPORT' }
  | { type: 'FAIL'; message: string };

export function deckReducer(state: DeckState, action: DeckAction): DeckState {
  switch (action.type) {
    case 'START_LOADING':
      return { phase: 'LOADING_DATA' };
    case 'LOADED':
      return { phase: 'PLAYING_SLIDE', data: action.data, slideIndex: 0 };
    case 'REFRESH_DATA':
      if (!('data' in state)) {
        return { phase: 'PLAYING_SLIDE', data: action.data, slideIndex: 0 };
      }
      return { ...state, data: action.data };
    case 'NEXT_SLIDE':
      if (!('data' in state)) return state;
      if (state.slideIndex + 1 >= TOTAL_SLIDES) {
        return {
          phase: 'FINISHED_DECK',
          data: state.data,
          slideIndex: TOTAL_SLIDES - 1,
        };
      }
      return {
        phase: 'PLAYING_SLIDE',
        data: state.data,
        slideIndex: state.slideIndex + 1,
      };
    case 'PREV_SLIDE':
      if (!('data' in state)) return state;
      return {
        phase: 'PLAYING_SLIDE',
        data: state.data,
        slideIndex: Math.max(0, state.slideIndex - 1),
      };
    case 'PAUSE':
      if (state.phase !== 'PLAYING_SLIDE') return state;
      return {
        phase: 'PAUSED_BY_HOLD',
        data: state.data,
        slideIndex: state.slideIndex,
      };
    case 'RESUME':
      if (state.phase !== 'PAUSED_BY_HOLD') return state;
      return {
        phase: 'PLAYING_SLIDE',
        data: state.data,
        slideIndex: state.slideIndex,
      };
    case 'START_EXPORT':
      if (!('data' in state)) return state;
      return {
        phase: 'GENERATING_SHARE_IMAGE',
        data: state.data,
        slideIndex: state.slideIndex,
      };
    case 'FINISH_EXPORT':
      if (!('data' in state)) return state;
      return {
        phase: 'FINISHED_DECK',
        data: state.data,
        slideIndex: state.slideIndex,
      };
    case 'FAIL':
      return { phase: 'ERROR', message: action.message };
    default:
      return state;
  }
}

interface StoryDeckProps {
  year: number;
  shareToken?: string;
  refreshKey?: number;
  onClose?: () => void;
}

export const StoryDeck: React.FC<StoryDeckProps> = ({
  year,
  shareToken,
  refreshKey = 0,
  onClose,
}) => {
  const [state, dispatch] = useReducer(deckReducer, { phase: 'LOADING_DATA' });
  const [slideProgressPct, setSlideProgressPct] = useState(0);

  const cardRef = useRef<HTMLDivElement>(null);
  const elapsedMsRef = useRef(0);
  const pointerStartRef = useRef<{ x: number; y: number; time: number } | null>(
    null
  );
  const didDragRef = useRef(false);

  const currentSlideIndex = 'slideIndex' in state ? state.slideIndex : -1;

  useEffect(() => {
    let active = true;
    let asyncRefreshTimer: ReturnType<typeof setTimeout> | undefined;

    dispatch({ type: 'START_LOADING' });
    elapsedMsRef.current = 0;
    setSlideProgressPct(0);

    const load = async () => {
      try {
        const payload = shareToken
          ? await fetchSharedWrapped(shareToken)
          : await fetchWrappedByYear(year);
        if (!active) return;
        dispatch({ type: 'LOADED', data: payload });

        // Tras un alta manual con markAsRead, el backend recalcula el snapshot en @Async.
        // Hacemos un refresco silencioso para capturar el snapshot recién actualizado si había uno previo.
        if (!shareToken && refreshKey > 0) {
          asyncRefreshTimer = setTimeout(async () => {
            try {
              const refreshed = await fetchWrappedByYear(year);
              if (active) {
                dispatch({ type: 'REFRESH_DATA', data: refreshed });
              }
            } catch {
              // Ignoramos errores del refresco silencioso; ya tenemos datos visibles.
            }
          }, 1200);
        }
      } catch (err) {
        if (active) {
          dispatch({
            type: 'FAIL',
            message:
              err instanceof Error
                ? err.message
                : 'No se pudo cargar el Wrapped anual',
          });
        }
      }
    };
    load();
    return () => {
      active = false;
      if (asyncRefreshTimer) {
        clearTimeout(asyncRefreshTimer);
      }
    };
  }, [year, shareToken, refreshKey]);

  // Reiniciar el progreso al cambiar de diapositiva
  useEffect(() => {
    elapsedMsRef.current = 0;
    setSlideProgressPct(0);
  }, [currentSlideIndex]);

  // Auto-avance y barra animada sincronizada con PAUSED_BY_HOLD
  useEffect(() => {
    if (state.phase !== 'PLAYING_SLIDE') return;
    if (state.slideIndex >= TOTAL_SLIDES - 1) {
      setSlideProgressPct(100);
      return;
    }

    let rafId = 0;
    let lastTimestamp = performance.now();

    const tick = (now: number) => {
      const delta = now - lastTimestamp;
      lastTimestamp = now;
      elapsedMsRef.current += delta;

      const pct = Math.min(100, (elapsedMsRef.current / SLIDE_DURATION_MS) * 100);
      setSlideProgressPct(pct);

      if (elapsedMsRef.current >= SLIDE_DURATION_MS) {
        dispatch({ type: 'NEXT_SLIDE' });
        return;
      }

      rafId = requestAnimationFrame(tick);
    };

    rafId = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(rafId);
  }, [state.phase, currentSlideIndex]);

  // Navegación por teclado (accesibilidad desktop)
  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'ArrowRight') {
        dispatch({ type: 'NEXT_SLIDE' });
      } else if (e.key === 'ArrowLeft') {
        dispatch({ type: 'PREV_SLIDE' });
      } else if (e.key === 'Escape' && onClose) {
        onClose();
      }
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, [onClose]);

  const handlePointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    if (isInteractiveTarget(e.target)) return;
    didDragRef.current = false;
    pointerStartRef.current = {
      x: e.clientX,
      y: e.clientY,
      time: performance.now(),
    };
    dispatch({ type: 'PAUSE' });
  };

  const handlePointerUp = (e: React.PointerEvent<HTMLDivElement>) => {
    const start = pointerStartRef.current;
    pointerStartRef.current = null;
    dispatch({ type: 'RESUME' });

    if (!start || didDragRef.current || isInteractiveTarget(e.target)) {
      didDragRef.current = false;
      return;
    }

    const dt = performance.now() - start.time;
    const dx = Math.abs(e.clientX - start.x);
    const dy = Math.abs(e.clientY - start.y);

    if (dt <= TAP_MAX_DURATION_MS && dx <= TAP_MAX_MOVEMENT_PX && dy <= TAP_MAX_MOVEMENT_PX) {
      const rect = cardRef.current?.getBoundingClientRect();
      if (!rect) return;
      const relativeX = e.clientX - rect.left;
      if (relativeX < rect.width * 0.3) {
        dispatch({ type: 'PREV_SLIDE' });
      } else if (currentSlideIndex < TOTAL_SLIDES - 1) {
        dispatch({ type: 'NEXT_SLIDE' });
      }
    }
  };

  const handlePointerCancelOrLeave = () => {
    pointerStartRef.current = null;
    dispatch({ type: 'RESUME' });
  };

  const handleDragEnd = (
    _event: MouseEvent | TouchEvent | PointerEvent,
    info: PanInfo
  ) => {
    pointerStartRef.current = null;
    dispatch({ type: 'RESUME' });

    if (
      info.offset.x < -SWIPE_OFFSET_THRESHOLD_PX ||
      info.velocity.x < -SWIPE_VELOCITY_THRESHOLD
    ) {
      if (currentSlideIndex < TOTAL_SLIDES - 1) {
        dispatch({ type: 'NEXT_SLIDE' });
      }
    } else if (
      info.offset.x > SWIPE_OFFSET_THRESHOLD_PX ||
      info.velocity.x > SWIPE_VELOCITY_THRESHOLD
    ) {
      if (currentSlideIndex > 0) {
        dispatch({ type: 'PREV_SLIDE' });
      }
    }
  };

  const handleExportImage = async (shareUrl: string) => {
    if (!cardRef.current || !('data' in state)) return;
    dispatch({ type: 'START_EXPORT' });
    try {
      await captureAndShareCard(cardRef.current, shareUrl, state.data.year);
    } finally {
      dispatch({ type: 'FINISH_EXPORT' });
    }
  };

  if (state.phase === 'LOADING_DATA') {
    return (
      <div className="flex h-[640px] w-full max-w-sm flex-col items-center justify-center rounded-3xl border border-slate-800 bg-slate-900 p-8 text-center">
        <Loader2 className="mb-3 h-8 w-8 animate-spin text-indigo-400" />
        <p className="text-sm font-medium text-slate-300">
          Cargando tu Reading Wrapped...
        </p>
      </div>
    );
  }

  if (state.phase === 'ERROR') {
    return (
      <div className="flex h-[420px] w-full max-w-sm flex-col items-center justify-center rounded-3xl border border-rose-500/30 bg-slate-900 p-8 text-center">
        <p className="mb-4 text-sm text-rose-300">{state.message}</p>
        {onClose && (
          <button
            type="button"
            onClick={onClose}
            className="rounded-xl bg-slate-800 px-4 py-2 text-xs font-semibold text-slate-200"
          >
            Volver
          </button>
        )}
      </div>
    );
  }

  const { data, slideIndex } = state;

  return (
    <div className="relative mx-auto w-full max-w-sm select-none">
      <div
        ref={cardRef}
        onPointerDown={handlePointerDown}
        onPointerUp={handlePointerUp}
        onPointerCancel={handlePointerCancelOrLeave}
        onPointerLeave={handlePointerCancelOrLeave}
        className="relative flex h-[640px] w-full touch-pan-y flex-col overflow-hidden rounded-3xl border border-slate-800 bg-gradient-to-br from-slate-900 via-slate-950 to-indigo-950 shadow-2xl"
      >
        {/* Barras superiores tipo Stories con progreso animado */}
        <div className="z-20 flex gap-1.5 px-4 pt-4">
          {Array.from({ length: TOTAL_SLIDES }).map((_, idx) => {
            const widthPct =
              idx < slideIndex
                ? 100
                : idx === slideIndex
                ? slideIndex === TOTAL_SLIDES - 1
                  ? 100
                  : slideProgressPct
                : 0;
            return (
              <div
                key={idx}
                className="h-1 flex-1 overflow-hidden rounded-full bg-slate-800"
              >
                <div
                  className="h-full rounded-full bg-indigo-400"
                  style={{ width: `${widthPct}%` }}
                />
              </div>
            );
          })}
        </div>

        {/* Indicador de pausa al mantener presionado */}
        {state.phase === 'PAUSED_BY_HOLD' && (
          <div className="pointer-events-none absolute left-4 top-8 z-30 inline-flex items-center gap-1 rounded-full bg-slate-900/80 px-2.5 py-1 text-[10px] font-semibold text-slate-300">
            <Pause className="h-3 w-3 text-indigo-400" />
            Pausado
          </div>
        )}

        {/* Botón cerrar */}
        {onClose && (
          <button
            type="button"
            onClick={onClose}
            className="absolute right-4 top-8 z-30 rounded-full bg-slate-900/80 p-1.5 text-slate-400 hover:text-white"
          >
            <X className="h-4 w-4" />
          </button>
        )}

        {/* Contenido animado con Framer Motion (Tap + Swipe horizontal) */}
        <div className="relative flex-1 overflow-hidden">
          <AnimatePresence mode="wait">
            <motion.div
              key={slideIndex}
              drag="x"
              dragConstraints={{ left: 0, right: 0 }}
              dragElastic={0.2}
              onDragStart={() => {
                didDragRef.current = true;
              }}
              onDragEnd={handleDragEnd}
              initial={{ opacity: 0, x: 40 }}
              animate={{ opacity: 1, x: 0 }}
              exit={{ opacity: 0, x: -40 }}
              transition={{ duration: 0.25 }}
              className="h-full w-full cursor-grab active:cursor-grabbing"
            >
              {slideIndex === 0 && <SlideSummary data={data} />}
              {slideIndex === 1 && <SlideGenres data={data} />}
              {slideIndex === 2 && (
                <SlideArchetype
                  data={data}
                  isSharedView={Boolean(shareToken)}
                  onExportImage={handleExportImage}
                />
              )}
            </motion.div>
          </AnimatePresence>
        </div>

        {/* Controles inferiores de navegación */}
        <div className="z-20 flex items-center justify-between border-t border-slate-800/80 bg-slate-950/60 px-4 py-2.5">
          <button
            type="button"
            disabled={slideIndex === 0}
            onClick={() => dispatch({ type: 'PREV_SLIDE' })}
            className="flex items-center gap-1 text-xs font-semibold text-slate-300 disabled:opacity-30"
          >
            <ChevronLeft className="h-4 w-4" />
            Anterior
          </button>
          <span className="text-[11px] font-medium text-slate-500">
            {slideIndex + 1} / {TOTAL_SLIDES}
          </span>
          <button
            type="button"
            disabled={slideIndex === TOTAL_SLIDES - 1}
            onClick={() => dispatch({ type: 'NEXT_SLIDE' })}
            className="flex items-center gap-1 text-xs font-semibold text-indigo-400 disabled:opacity-30"
          >
            Siguiente
            <ChevronRight className="h-4 w-4" />
          </button>
        </div>
      </div>
    </div>
  );
};

import React, { useEffect, useState } from 'react';
import {
  ApiProblemError,
  fetchImportJobStatus,
  ImportJobStatusResponse,
} from '../../api/wrappedClient';
import { AlertTriangle, CheckCircle2, Info, Loader2, WifiOff, XCircle } from 'lucide-react';

const POLL_INTERVAL_MS = 2000;
const MAX_TRANSIENT_RETRIES = 3;

interface ProgressBarProps {
  jobId: string;
  resumedFromConflict?: boolean;
  onCompleted: (job: ImportJobStatusResponse) => void;
  onFailed: (reason: string) => void;
}

function isRetryablePollingError(err: unknown): boolean {
  if (err instanceof ApiProblemError) {
    // 404/400/403 son definitivos; 5xx/429/408 pueden ser transitorios
    return err.status >= 500 || err.status === 429 || err.status === 408;
  }
  // Errores de red (TypeError: Failed to fetch, etc.) son transitorios
  return true;
}

export const ProgressBar: React.FC<ProgressBarProps> = ({
  jobId,
  resumedFromConflict = false,
  onCompleted,
  onFailed,
}) => {
  const [statusData, setStatusData] = useState<ImportJobStatusResponse | null>(
    null
  );
  const [transientRetries, setTransientRetries] = useState(0);

  useEffect(() => {
    let active = true;
    let consecutiveErrors = 0;
    let timerId: ReturnType<typeof setTimeout> | undefined;

    const scheduleNext = () => {
      if (!active) return;
      timerId = setTimeout(poll, POLL_INTERVAL_MS);
    };

    const poll = async () => {
      try {
        const res = await fetchImportJobStatus(jobId);
        if (!active) return;

        consecutiveErrors = 0;
        setTransientRetries(0);
        setStatusData(res);

        if (res.status === 'COMPLETED' || res.status === 'PARTIAL_SUCCESS') {
          onCompleted(res);
          return;
        }
        if (res.status === 'FAILED') {
          onFailed(
            res.errors?.[0]?.reason ||
              'El archivo CSV no pudo ser procesado. Verifica el formato.'
          );
          return;
        }

        scheduleNext();
      } catch (err) {
        if (!active) return;

        if (isRetryablePollingError(err) && consecutiveErrors < MAX_TRANSIENT_RETRIES) {
          consecutiveErrors += 1;
          setTransientRetries(consecutiveErrors);
          scheduleNext();
          return;
        }

        onFailed(
          err instanceof Error ? err.message : 'Error consultando estado'
        );
      }
    };

    poll();

    return () => {
      active = false;
      if (timerId) {
        clearTimeout(timerId);
      }
    };
  }, [jobId, onCompleted, onFailed]);

  const pct = statusData?.progressPercentage ?? 5;
  const processed = statusData?.processedRows ?? 0;
  const total = statusData?.totalRows ?? 0;
  const failed = statusData?.failedRows ?? 0;

  return (
    <div className="w-full rounded-2xl border border-brand-neutral-80/70 bg-brand-success-main/35 p-6 shadow-brand-4">
      {resumedFromConflict && (
        <div className="mb-3 flex items-center gap-2 rounded-xl border border-brand-warning-border bg-brand-warning-bg px-3 py-2 text-xs text-brand-success-pressed">
          <Info className="h-4 w-4 shrink-0 text-brand-warning-pressed" />
          <span>
            Este archivo ya estaba en proceso. Retomando seguimiento en vivo sin volver a subirlo.
          </span>
        </div>
      )}

      {transientRetries > 0 && (
        <div className="mb-3 flex items-center gap-2 rounded-xl border border-brand-warning-border bg-brand-warning-bg px-3 py-2 text-xs text-brand-success-pressed">
          <WifiOff className="h-4 w-4 shrink-0 text-brand-warning-pressed" />
          <span>
            Conexión inestable. Reintentando consulta ({transientRetries}/{MAX_TRANSIENT_RETRIES})...
          </span>
        </div>
      )}

      <div className="mb-3 flex items-center justify-between">
        <div className="flex items-center gap-2.5">
          {statusData?.status === 'COMPLETED' ? (
            <CheckCircle2 className="h-5 w-5 text-brand-success-focus" />
          ) : statusData?.status === 'PARTIAL_SUCCESS' ? (
            <AlertTriangle className="h-5 w-5 text-brand-warning-main" />
          ) : statusData?.status === 'FAILED' ? (
            <XCircle className="h-5 w-5 text-brand-danger-bg" />
          ) : (
            <Loader2 className="h-5 w-5 animate-spin text-brand-warning-main" />
          )}
          <span className="text-sm font-semibold text-brand-gray-10">
            {statusData?.status === 'PENDING'
              ? 'En cola de procesamiento (SQS)...'
              : statusData?.status === 'PROCESSING'
              ? 'Enriqueciendo libros con OpenLibrary...'
              : 'Procesando historial lector...'}
          </span>
        </div>
        <span className="font-mono text-sm font-bold text-brand-warning-main">
          {pct}%
        </span>
      </div>

      <div className="h-3 w-full overflow-hidden rounded-full bg-brand-success-pressed/45">
        <div
          className="h-full rounded-full bg-brand-warning-main transition-all duration-500"
          style={{ width: `${Math.max(5, pct)}%` }}
        />
      </div>

      <div className="mt-3 flex justify-between text-xs text-brand-warning-bg">
        <span>
          Libros procesados: <strong className="text-brand-gray-10">{processed}</strong>
          {total > 0 ? ` / ${total}` : ''}
        </span>
        {failed > 0 && (
          <span className="text-brand-warning-main">
            Filas omitidas: <strong>{failed}</strong>
          </span>
        )}
      </div>
    </div>
  );
};

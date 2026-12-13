import React, { useEffect, useState } from 'react';
import {
  fetchImportJobStatus,
  ImportJobStatusResponse,
} from '../../api/wrappedClient';
import { AlertTriangle, CheckCircle2, Info, Loader2, XCircle } from 'lucide-react';

interface ProgressBarProps {
  jobId: string;
  resumedFromConflict?: boolean;
  onCompleted: (job: ImportJobStatusResponse) => void;
  onFailed: (reason: string) => void;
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

  useEffect(() => {
    let active = true;

    const poll = async () => {
      try {
        const res = await fetchImportJobStatus(jobId);
        if (!active) return;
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
      } catch (err) {
        if (!active) return;
        onFailed(err instanceof Error ? err.message : 'Error consultando estado');
      }
    };

    poll();
    const timer = setInterval(poll, 2000);
    return () => {
      active = false;
      clearInterval(timer);
    };
  }, [jobId, onCompleted, onFailed]);

  const pct = statusData?.progressPercentage ?? 5;
  const processed = statusData?.processedRows ?? 0;
  const total = statusData?.totalRows ?? 0;
  const failed = statusData?.failedRows ?? 0;

  return (
    <div className="w-full rounded-2xl border border-slate-800 bg-slate-900/80 p-6 shadow-xl">
      {resumedFromConflict && (
        <div className="mb-3 flex items-center gap-2 rounded-xl border border-indigo-500/30 bg-indigo-950/40 px-3 py-2 text-xs text-indigo-200">
          <Info className="h-4 w-4 shrink-0 text-indigo-400" />
          <span>
            Este archivo ya estaba en proceso. Retomando seguimiento en vivo sin volver a subirlo.
          </span>
        </div>
      )}
      <div className="mb-3 flex items-center justify-between">
        <div className="flex items-center gap-2.5">
          {statusData?.status === 'COMPLETED' ? (
            <CheckCircle2 className="h-5 w-5 text-emerald-400" />
          ) : statusData?.status === 'PARTIAL_SUCCESS' ? (
            <AlertTriangle className="h-5 w-5 text-amber-400" />
          ) : statusData?.status === 'FAILED' ? (
            <XCircle className="h-5 w-5 text-rose-400" />
          ) : (
            <Loader2 className="h-5 w-5 animate-spin text-indigo-400" />
          )}
          <span className="text-sm font-semibold text-slate-200">
            {statusData?.status === 'PENDING'
              ? 'En cola de procesamiento (SQS)...'
              : statusData?.status === 'PROCESSING'
              ? 'Enriqueciendo libros con OpenLibrary...'
              : 'Procesando historial lector...'}
          </span>
        </div>
        <span className="font-mono text-sm font-bold text-indigo-400">
          {pct}%
        </span>
      </div>

      <div className="h-3 w-full overflow-hidden rounded-full bg-slate-800">
        <div
          className="h-full rounded-full bg-gradient-to-r from-indigo-500 via-purple-500 to-pink-500 transition-all duration-500"
          style={{ width: `${Math.max(5, pct)}%` }}
        />
      </div>

      <div className="mt-3 flex justify-between text-xs text-slate-400">
        <span>
          Libros procesados: <strong className="text-slate-200">{processed}</strong>
          {total > 0 ? ` / ${total}` : ''}
        </span>
        {failed > 0 && (
          <span className="text-amber-400">
            Filas omitidas: <strong>{failed}</strong>
          </span>
        )}
      </div>
    </div>
  );
};

import React, { useCallback, useEffect, useReducer, useState } from 'react';
import { computeFileSha256 } from '../../utils/fileHash';
import {
  ApiProblemError,
  ImportJobStatusResponse,
  requestCsvPresignedUrl,
  RowErrorDetail,
  uploadBinaryToS3,
} from '../../api/wrappedClient';
import { ProgressBar } from './ProgressBar';
import {
  AlertTriangle,
  CheckCircle2,
  FileSpreadsheet,
  RotateCcw,
  Sparkles,
  UploadCloud,
} from 'lucide-react';

const MAX_FILE_SIZE_BYTES = 5 * 1024 * 1024; // 5 MB
const ACTIVE_JOB_STORAGE_KEY = 'rw_active_import_job_v1';

export type SourceFormat = 'AUTO' | 'GOODREADS' | 'STORYGRAPH';

export type UploaderState =
  | { phase: 'IDLE'; sourceFormat: SourceFormat }
  | { phase: 'COMPUTING_HASH'; file: File; sourceFormat: SourceFormat }
  | {
      phase: 'REQUESTING_PRESIGNED_URL';
      file: File;
      sha256: string;
      sourceFormat: SourceFormat;
    }
  | { phase: 'UPLOADING_TO_S3'; file: File; jobId: string }
  | {
      phase: 'POLLING_STATUS';
      jobId: string;
      fileName: string;
      resumedFromConflict: boolean;
    }
  | { phase: 'READY_SUCCESS'; jobId: string; processedRows: number }
  | {
      phase: 'READY_WITH_WARNINGS';
      jobId: string;
      processedRows: number;
      warnings: RowErrorDetail[];
    }
  | { phase: 'ERROR'; message: string };

export type UploaderAction =
  | { type: 'SET_FORMAT'; format: SourceFormat }
  | { type: 'START_HASH'; file: File; format: SourceFormat }
  | {
      type: 'HASH_READY';
      file: File;
      sha256: string;
      format: SourceFormat;
    }
  | { type: 'START_S3_UPLOAD'; file: File; jobId: string }
  | {
      type: 'START_POLLING';
      jobId: string;
      fileName: string;
      resumedFromConflict: boolean;
    }
  | {
      type: 'IMPORT_FINISHED';
      jobId: string;
      processedRows: number;
      warnings: RowErrorDetail[];
    }
  | { type: 'FAIL'; message: string }
  | { type: 'RESET' };

export function uploaderReducer(
  state: UploaderState,
  action: UploaderAction
): UploaderState {
  switch (action.type) {
    case 'SET_FORMAT':
      return { phase: 'IDLE', sourceFormat: action.format };
    case 'START_HASH':
      return {
        phase: 'COMPUTING_HASH',
        file: action.file,
        sourceFormat: action.format,
      };
    case 'HASH_READY':
      return {
        phase: 'REQUESTING_PRESIGNED_URL',
        file: action.file,
        sha256: action.sha256,
        sourceFormat: action.format,
      };
    case 'START_S3_UPLOAD':
      return {
        phase: 'UPLOADING_TO_S3',
        file: action.file,
        jobId: action.jobId,
      };
    case 'START_POLLING':
      return {
        phase: 'POLLING_STATUS',
        jobId: action.jobId,
        fileName: action.fileName,
        resumedFromConflict: action.resumedFromConflict,
      };
    case 'IMPORT_FINISHED':
      if (action.warnings.length > 0) {
        return {
          phase: 'READY_WITH_WARNINGS',
          jobId: action.jobId,
          processedRows: action.processedRows,
          warnings: action.warnings,
        };
      }
      return {
        phase: 'READY_SUCCESS',
        jobId: action.jobId,
        processedRows: action.processedRows,
      };
    case 'FAIL':
      return { phase: 'ERROR', message: action.message };
    case 'RESET':
      return {
        phase: 'IDLE',
        sourceFormat:
          'sourceFormat' in state ? state.sourceFormat : 'AUTO',
      };
    default:
      return state;
  }
}

async function detectCsvFormatFromHeader(
  file: File,
  selectedFormat: SourceFormat
): Promise<SourceFormat> {
  if (selectedFormat !== 'AUTO') {
    return selectedFormat;
  }
  try {
    const sample = await file.slice(0, 4096).text();
    const firstLine = sample.split(/\r?\n/, 1)[0] || '';
    if (
      firstLine.includes('Read Status') ||
      firstLine.includes('ISBN/UID')
    ) {
      return 'STORYGRAPH';
    }
    if (
      firstLine.includes('Exclusive Shelf') ||
      firstLine.includes('Book Id')
    ) {
      return 'GOODREADS';
    }
  } catch {
    // Fallback a AUTO si no se puede leer la cabecera en cliente
  }
  return file.name.toLowerCase().includes('storygraph') ? 'STORYGRAPH' : 'AUTO';
}

interface CsvDropzoneProps {
  onOpenWrapped: () => void;
}

function readActiveJobFromSession(): UploaderState {
  try {
    const raw = sessionStorage.getItem(ACTIVE_JOB_STORAGE_KEY);
    if (!raw) {
      return { phase: 'IDLE', sourceFormat: 'AUTO' };
    }
    const parsed = JSON.parse(raw) as {
      jobId?: string;
      fileName?: string;
      resumedFromConflict?: boolean;
    };
    if (typeof parsed.jobId === 'string' && parsed.jobId.length > 0) {
      return {
        phase: 'POLLING_STATUS',
        jobId: parsed.jobId,
        fileName: parsed.fileName || 'import.csv',
        resumedFromConflict: Boolean(parsed.resumedFromConflict),
      };
    }
  } catch {
    // Ignore storage errors
  }
  return { phase: 'IDLE', sourceFormat: 'AUTO' };
}

export const CsvDropzone: React.FC<CsvDropzoneProps> = ({ onOpenWrapped }) => {
  const [state, dispatch] = useReducer(
    uploaderReducer,
    undefined,
    readActiveJobFromSession
  );
  const [isDragging, setIsDragging] = useState(false);

  // Persistir el job activo en sessionStorage para retomar polling tras recargar la pestaña
  useEffect(() => {
    try {
      if (state.phase === 'POLLING_STATUS') {
        sessionStorage.setItem(
          ACTIVE_JOB_STORAGE_KEY,
          JSON.stringify({
            jobId: state.jobId,
            fileName: state.fileName,
            resumedFromConflict: state.resumedFromConflict,
          })
        );
      } else {
        sessionStorage.removeItem(ACTIVE_JOB_STORAGE_KEY);
      }
    } catch {
      // Ignore storage errors
    }
  }, [state]);

  const handleFileSelected = async (file: File) => {
    const currentFormat =
      'sourceFormat' in state ? state.sourceFormat : 'AUTO';

    if (!file.name.toLowerCase().endsWith('.csv')) {
      dispatch({
        type: 'FAIL',
        message: 'Solo se permiten archivos con extensión .csv',
      });
      return;
    }

    if (file.size === 0) {
      dispatch({
        type: 'FAIL',
        message: 'El archivo CSV está vacío (0 bytes). Selecciona una exportación válida.',
      });
      return;
    }

    if (file.size > MAX_FILE_SIZE_BYTES) {
      dispatch({
        type: 'FAIL',
        message: 'El archivo supera el límite máximo permitido de 5 MB.',
      });
      return;
    }

    try {
      const detectedFormat = await detectCsvFormatFromHeader(
        file,
        currentFormat
      );

      dispatch({ type: 'START_HASH', file, format: detectedFormat });
      const sha256 = await computeFileSha256(file);

      dispatch({
        type: 'HASH_READY',
        file,
        sha256,
        format: detectedFormat,
      });

      const { conflict, data } = await requestCsvPresignedUrl({
        fileName: file.name,
        fileSha256: sha256,
        fileSizeBytes: file.size,
        sourceFormat: detectedFormat,
      });

      // Si recibimos 409 Conflict (idempotencia en vuelo), pasamos directo a polling sin re-subir a S3
      if (!conflict) {
        if (!data.uploadUrl) {
          throw new Error('El servidor no devolvió una URL de subida válida.');
        }
        dispatch({ type: 'START_S3_UPLOAD', file, jobId: data.jobId });
        await uploadBinaryToS3(data.uploadUrl, file, 'text/csv');
      }

      dispatch({
        type: 'START_POLLING',
        jobId: data.jobId,
        fileName: file.name,
        resumedFromConflict: conflict,
      });
    } catch (err) {
      let message = 'Error inesperado al iniciar la importación';
      if (err instanceof ApiProblemError) {
        const fieldSummary = err.fieldErrors
          ? Object.values(err.fieldErrors).join(' · ')
          : '';
        message = fieldSummary ? `${err.detail} (${fieldSummary})` : err.detail;
      } else if (err instanceof Error) {
        message = err.message;
      }
      dispatch({
        type: 'FAIL',
        message,
      });
    }
  };

  const handleDragEnter = (e: React.DragEvent<HTMLLabelElement>) => {
    e.preventDefault();
    e.stopPropagation();
    setIsDragging(true);
  };

  const handleDragOver = (e: React.DragEvent<HTMLLabelElement>) => {
    e.preventDefault();
    e.stopPropagation();
    if (!isDragging) {
      setIsDragging(true);
    }
  };

  const handleDragLeave = (e: React.DragEvent<HTMLLabelElement>) => {
    e.preventDefault();
    e.stopPropagation();
    if (e.currentTarget.contains(e.relatedTarget as Node | null)) {
      return;
    }
    setIsDragging(false);
  };

  const handleDrop = (e: React.DragEvent<HTMLLabelElement>) => {
    e.preventDefault();
    e.stopPropagation();
    setIsDragging(false);
    const droppedFile = e.dataTransfer.files?.[0];
    if (droppedFile) {
      handleFileSelected(droppedFile);
    }
  };

  const handlePollingComplete = useCallback(
    (job: ImportJobStatusResponse) => {
      if (state.phase !== 'POLLING_STATUS') return;
      const warnings = job.errors || [];

      // Si el backend terminó COMPLETED pero no se importó ninguna lectura válida (processedRows === 0),
      // evitamos redirigir al Wrapped (daría 404) y mostramos un mensaje claro al usuario.
      if (job.processedRows === 0) {
        dispatch({
          type: 'FAIL',
          message:
            'El CSV se procesó correctamente, pero no se encontraron libros en estado "read" con una fecha de lectura válida.',
        });
        return;
      }

      dispatch({
        type: 'IMPORT_FINISHED',
        jobId: state.jobId,
        processedRows: job.processedRows,
        warnings,
      });

      if (warnings.length === 0) {
        onOpenWrapped();
      }
    },
    [state, onOpenWrapped]
  );

  const handlePollingFailed = useCallback((reason: string) => {
    dispatch({ type: 'FAIL', message: reason });
  }, []);

  return (
    <div className="mx-auto w-full max-w-md space-y-5">
      {/* Selector de formato origen */}
      {state.phase === 'IDLE' && (
        <div className="flex rounded-xl bg-brand-success-main/35 p-1 ring-1 ring-brand-neutral-80/60">
          {(['AUTO', 'GOODREADS', 'STORYGRAPH'] as const).map((fmt) => (
            <button
              key={fmt}
              type="button"
              onClick={() => dispatch({ type: 'SET_FORMAT', format: fmt })}
              className={`flex-1 rounded-lg py-2 text-xs font-semibold transition ${
                state.sourceFormat === fmt
                  ? 'bg-brand-warning-main text-brand-success-pressed shadow-brand-2'
                  : 'text-brand-warning-bg hover:text-brand-gray-10'
              }`}
            >
              {fmt === 'AUTO'
                ? 'Auto-detectar'
                : fmt === 'GOODREADS'
                ? 'Goodreads'
                : 'StoryGraph'}
            </button>
          ))}
        </div>
      )}

      {/* Zona de carga Drag & Drop real */}
      {state.phase === 'IDLE' && (
        <label
          onDragEnter={handleDragEnter}
          onDragOver={handleDragOver}
          onDragLeave={handleDragLeave}
          onDrop={handleDrop}
          className={`group flex cursor-pointer flex-col items-center justify-center rounded-3xl border-2 border-dashed p-8 text-center transition ${
            isDragging
              ? 'scale-[1.01] border-brand-warning-main bg-brand-warning-main/25 shadow-brand-4'
              : 'border-brand-warning-main/80 bg-brand-success-main/25 hover:border-brand-warning-main hover:bg-brand-success-main/35'
          }`}
        >
          <div
            className={`mb-4 flex h-16 w-16 items-center justify-center rounded-2xl transition ${
              isDragging
                ? 'scale-110 bg-brand-warning-main text-brand-success-pressed'
                : 'bg-brand-warning-main text-brand-success-pressed group-hover:scale-110'
            }`}
          >
            <UploadCloud className="h-8 w-8" />
          </div>
          <p className="text-base font-semibold text-brand-gray-10">
            {isDragging
              ? 'Suelta aquí tu archivo CSV'
              : 'Arrastra o sube tu historial de lectura (.csv)'}
          </p>
          <p className="mt-1 text-xs text-brand-warning-bg">
            Subida directa a S3 con validación SHA-256 en el navegador (máx. 5 MB)
          </p>
          <input
            type="file"
            accept=".csv,text/csv"
            className="hidden"
            onChange={(e) => {
              const f = e.target.files?.[0];
              if (f) handleFileSelected(f);
              e.target.value = '';
            }}
          />
        </label>
      )}

      {/* Estados intermedios antes del polling */}
      {(state.phase === 'COMPUTING_HASH' ||
        state.phase === 'REQUESTING_PRESIGNED_URL' ||
        state.phase === 'UPLOADING_TO_S3') && (
        <div className="rounded-2xl border border-brand-neutral-80/70 bg-brand-success-main/35 p-6 text-center">
          <FileSpreadsheet className="mx-auto mb-3 h-8 w-8 animate-pulse text-brand-warning-main" />
          <p className="text-sm font-medium text-brand-gray-10">
            {state.phase === 'COMPUTING_HASH' &&
              'Calculando huella digital SHA-256 (Web Crypto API)...'}
            {state.phase === 'REQUESTING_PRESIGNED_URL' &&
              'Solicitando Presigned URL segura a S3...'}
            {state.phase === 'UPLOADING_TO_S3' &&
              'Subiendo archivo CSV directo a Amazon S3...'}
          </p>
        </div>
      )}

      {/* Barra de progreso con Polling cada 2s */}
      {state.phase === 'POLLING_STATUS' && (
        <ProgressBar
          jobId={state.jobId}
          resumedFromConflict={state.resumedFromConflict}
          onCompleted={handlePollingComplete}
          onFailed={handlePollingFailed}
        />
      )}

      {/* Resultado exitoso (COMPLETED) */}
      {state.phase === 'READY_SUCCESS' && (
        <div className="space-y-4 rounded-2xl border border-brand-success-border bg-brand-success-bg p-5 text-center">
          <CheckCircle2 className="mx-auto h-8 w-8 text-brand-success-main" />
          <div>
            <h4 className="text-sm font-semibold text-brand-success-pressed">
              ¡Importación completada!
            </h4>
            <p className="mt-1 text-xs text-brand-success-main">
              Se procesaron {state.processedRows} lectura(s) y tu Reading Wrapped está listo.
            </p>
          </div>
          <div className="flex flex-col gap-2">
            <button
              type="button"
              onClick={onOpenWrapped}
              className="flex w-full items-center justify-center gap-2 rounded-xl bg-brand-warning-main py-3 text-sm font-semibold text-brand-success-pressed shadow-brand-4 transition hover:bg-brand-warning-hover hover:text-brand-gray-10"
            >
              <Sparkles className="h-4 w-4" />
              Abrir mi Reading Wrapped
            </button>
            <button
              type="button"
              onClick={() => dispatch({ type: 'RESET' })}
              className="inline-flex w-full items-center justify-center gap-2 rounded-xl bg-brand-success-pressed py-2 text-xs font-semibold text-brand-cream hover:bg-brand-success-main"
            >
              <RotateCcw className="h-3.5 w-3.5" />
              Subir otro CSV
            </button>
          </div>
        </div>
      )}

      {/* Resultado con avisos (PARTIAL_SUCCESS) */}
      {state.phase === 'READY_WITH_WARNINGS' && (
        <div className="space-y-4 rounded-2xl border border-brand-warning-border bg-brand-warning-bg p-5">
          <div className="flex items-start gap-3">
            <AlertTriangle className="mt-0.5 h-5 w-5 shrink-0 text-brand-warning-pressed" />
            <div>
              <h4 className="text-sm font-semibold text-brand-success-pressed">
                Importación completada con {state.warnings.length} fila(s) omitida(s)
              </h4>
              <p className="mt-1 text-xs text-brand-gray-80">
                Se procesaron {state.processedRows} lectura(s) con éxito y tu Wrapped ya está listo.
              </p>
            </div>
          </div>

          <div className="max-h-36 overflow-y-auto rounded-xl border border-brand-warning-border bg-brand-gray-10 p-3 text-xs text-brand-gray-90">
            {state.warnings.map((w, idx) => (
              <div key={idx} className="border-b border-brand-gray-30 py-1.5 last:border-0">
                <span className="font-mono font-bold text-brand-warning-pressed">Fila #{w.rowNumber}</span>{' '}
                ({w.rawIdentifier}): {w.reason}
              </div>
            ))}
          </div>

          <div className="flex flex-col gap-2">
            <button
              type="button"
              onClick={onOpenWrapped}
              className="flex w-full items-center justify-center gap-2 rounded-xl bg-brand-warning-main py-3 text-sm font-semibold text-brand-success-pressed shadow-brand-4 transition hover:bg-brand-warning-hover hover:text-brand-gray-10"
            >
              <Sparkles className="h-4 w-4" />
              Abrir mi Reading Wrapped
            </button>
            <button
              type="button"
              onClick={() => dispatch({ type: 'RESET' })}
              className="inline-flex w-full items-center justify-center gap-2 rounded-xl bg-brand-success-pressed py-2 text-xs font-semibold text-brand-cream hover:bg-brand-success-main"
            >
              <RotateCcw className="h-3.5 w-3.5" />
              Subir otro CSV
            </button>
          </div>
        </div>
      )}

      {/* Estado de Error */}
      {state.phase === 'ERROR' && (
        <div className="space-y-4 rounded-2xl border border-brand-danger-border bg-brand-danger-bg p-5 text-center">
          <p className="text-sm font-medium text-brand-danger-pressed">{state.message}</p>
          <button
            type="button"
            onClick={() => dispatch({ type: 'RESET' })}
            className="inline-flex items-center gap-2 rounded-xl bg-brand-danger-main px-4 py-2 text-xs font-semibold text-brand-gray-10 hover:bg-brand-danger-hover"
          >
            <RotateCcw className="h-3.5 w-3.5" />
            Intentar nuevamente
          </button>
        </div>
      )}
    </div>
  );
};

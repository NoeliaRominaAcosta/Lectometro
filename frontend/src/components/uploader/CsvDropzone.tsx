import React, { useCallback, useReducer } from 'react';
import { computeFileSha256 } from '../../utils/fileHash';
import {
  ApiProblemError,
  requestCsvPresignedUrl,
  RowErrorDetail,
  uploadBinaryToS3,
} from '../../api/wrappedClient';
import { ProgressBar } from './ProgressBar';
import {
  AlertTriangle,
  FileSpreadsheet,
  RotateCcw,
  Sparkles,
  UploadCloud,
} from 'lucide-react';

const MAX_FILE_SIZE_BYTES = 5 * 1024 * 1024; // 5 MB

type UploaderState =
  | { phase: 'IDLE'; sourceFormat: 'GOODREADS' | 'STORYGRAPH' }
  | { phase: 'COMPUTING_HASH'; file: File; sourceFormat: 'GOODREADS' | 'STORYGRAPH' }
  | {
      phase: 'REQUESTING_PRESIGNED_URL';
      file: File;
      sha256: string;
      sourceFormat: 'GOODREADS' | 'STORYGRAPH';
    }
  | { phase: 'UPLOADING_TO_S3'; file: File; jobId: string }
  | { phase: 'POLLING_STATUS'; jobId: string; fileName: string }
  | { phase: 'READY_SUCCESS'; jobId: string }
  | { phase: 'READY_WITH_WARNINGS'; jobId: string; warnings: RowErrorDetail[] }
  | { phase: 'ERROR'; message: string };

type UploaderAction =
  | { type: 'SET_FORMAT'; format: 'GOODREADS' | 'STORYGRAPH' }
  | { type: 'START_HASH'; file: File; format: 'GOODREADS' | 'STORYGRAPH' }
  | {
      type: 'HASH_READY';
      file: File;
      sha256: string;
      format: 'GOODREADS' | 'STORYGRAPH';
    }
  | { type: 'START_S3_UPLOAD'; file: File; jobId: string }
  | { type: 'START_POLLING'; jobId: string; fileName: string }
  | { type: 'IMPORT_FINISHED'; jobId: string; warnings: RowErrorDetail[] }
  | { type: 'FAIL'; message: string }
  | { type: 'RESET' };

function uploaderReducer(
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
      };
    case 'IMPORT_FINISHED':
      if (action.warnings.length > 0) {
        return {
          phase: 'READY_WITH_WARNINGS',
          jobId: action.jobId,
          warnings: action.warnings,
        };
      }
      return { phase: 'READY_SUCCESS', jobId: action.jobId };
    case 'FAIL':
      return { phase: 'ERROR', message: action.message };
    case 'RESET':
      return {
        phase: 'IDLE',
        sourceFormat:
          'sourceFormat' in state ? state.sourceFormat : 'GOODREADS',
      };
    default:
      return state;
  }
}

interface CsvDropzoneProps {
  onOpenWrapped: () => void;
}

export const CsvDropzone: React.FC<CsvDropzoneProps> = ({ onOpenWrapped }) => {
  const [state, dispatch] = useReducer(uploaderReducer, {
    phase: 'IDLE',
    sourceFormat: 'GOODREADS',
  });

  const handleFileSelected = async (file: File) => {
    const currentFormat =
      'sourceFormat' in state ? state.sourceFormat : 'GOODREADS';

    if (!file.name.toLowerCase().endsWith('.csv')) {
      dispatch({
        type: 'FAIL',
        message: 'Solo se permiten archivos con extensión .csv',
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
      // Auto-detectar formato si el nombre menciona storygraph
      const detectedFormat: 'GOODREADS' | 'STORYGRAPH' = file.name
        .toLowerCase()
        .includes('storygraph')
        ? 'STORYGRAPH'
        : currentFormat;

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

  const handlePollingComplete = useCallback(
    (warnings: RowErrorDetail[]) => {
      if (state.phase !== 'POLLING_STATUS') return;
      dispatch({
        type: 'IMPORT_FINISHED',
        jobId: state.jobId,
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
        <div className="flex rounded-xl bg-slate-900 p-1 ring-1 ring-slate-800">
          {(['GOODREADS', 'STORYGRAPH'] as const).map((fmt) => (
            <button
              key={fmt}
              type="button"
              onClick={() => dispatch({ type: 'SET_FORMAT', format: fmt })}
              className={`flex-1 rounded-lg py-2 text-xs font-semibold transition ${
                state.sourceFormat === fmt
                  ? 'bg-indigo-600 text-white shadow'
                  : 'text-slate-400 hover:text-slate-200'
              }`}
            >
              {fmt === 'GOODREADS' ? 'Goodreads CSV' : 'The StoryGraph CSV'}
            </button>
          ))}
        </div>
      )}

      {/* Zona de carga Drag & Drop */}
      {state.phase === 'IDLE' && (
        <label className="group flex cursor-pointer flex-col items-center justify-center rounded-3xl border-2 border-dashed border-slate-700 bg-slate-900/60 p-8 text-center transition hover:border-indigo-500 hover:bg-slate-900">
          <div className="mb-4 flex h-16 w-16 items-center justify-center rounded-2xl bg-indigo-500/10 text-indigo-400 transition group-hover:scale-110 group-hover:bg-indigo-500/20">
            <UploadCloud className="h-8 w-8" />
          </div>
          <p className="text-base font-semibold text-slate-100">
            Sube tu historial de lectura (.csv)
          </p>
          <p className="mt-1 text-xs text-slate-400">
            Subida directa a S3 con validación SHA-256 en el navegador (máx. 5 MB)
          </p>
          <input
            type="file"
            accept=".csv,text/csv"
            className="hidden"
            onChange={(e) => {
              const f = e.target.files?.[0];
              if (f) handleFileSelected(f);
            }}
          />
        </label>
      )}

      {/* Estados intermedios antes del polling */}
      {(state.phase === 'COMPUTING_HASH' ||
        state.phase === 'REQUESTING_PRESIGNED_URL' ||
        state.phase === 'UPLOADING_TO_S3') && (
        <div className="rounded-2xl border border-slate-800 bg-slate-900/80 p-6 text-center">
          <FileSpreadsheet className="mx-auto mb-3 h-8 w-8 animate-pulse text-indigo-400" />
          <p className="text-sm font-medium text-slate-200">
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
          onCompleted={handlePollingComplete}
          onFailed={handlePollingFailed}
        />
      )}

      {/* Resultado con avisos (PARTIAL_SUCCESS) */}
      {state.phase === 'READY_WITH_WARNINGS' && (
        <div className="space-y-4 rounded-2xl border border-amber-500/30 bg-amber-950/20 p-5">
          <div className="flex items-start gap-3">
            <AlertTriangle className="mt-0.5 h-5 w-5 shrink-0 text-amber-400" />
            <div>
              <h4 className="text-sm font-semibold text-amber-200">
                Importación completada con {state.warnings.length} fila(s) omitida(s)
              </h4>
              <p className="mt-1 text-xs text-amber-300/80">
                El resto de tus libros se procesó con éxito y tu Wrapped ya está listo.
              </p>
            </div>
          </div>

          <div className="max-h-36 overflow-y-auto rounded-xl bg-slate-950/70 p-3 text-xs text-slate-300">
            {state.warnings.map((w, idx) => (
              <div key={idx} className="border-b border-slate-800 py-1.5 last:border-0">
                <span className="font-mono text-amber-400">Fila #{w.rowNumber}</span>{' '}
                ({w.rawIdentifier}): {w.reason}
              </div>
            ))}
          </div>

          <button
            type="button"
            onClick={onOpenWrapped}
            className="flex w-full items-center justify-center gap-2 rounded-xl bg-indigo-600 py-3 text-sm font-semibold text-white shadow-lg hover:bg-indigo-500"
          >
            <Sparkles className="h-4 w-4" />
            Abrir mi Reading Wrapped
          </button>
        </div>
      )}

      {/* Estado de Error */}
      {state.phase === 'ERROR' && (
        <div className="space-y-4 rounded-2xl border border-rose-500/30 bg-rose-950/20 p-5 text-center">
          <p className="text-sm font-medium text-rose-300">{state.message}</p>
          <button
            type="button"
            onClick={() => dispatch({ type: 'RESET' })}
            className="inline-flex items-center gap-2 rounded-xl bg-slate-800 px-4 py-2 text-xs font-semibold text-slate-200 hover:bg-slate-700"
          >
            <RotateCcw className="h-3.5 w-3.5" />
            Intentar nuevamente
          </button>
        </div>
      )}
    </div>
  );
};

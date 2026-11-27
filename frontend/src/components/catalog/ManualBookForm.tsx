import React, { useState } from 'react';
import {
  BookDto,
  createCommunityBook,
  requestCoverUploadUrl,
  uploadBinaryToS3,
} from '../../api/wrappedClient';
import { compressCoverImageToWebp } from '../../utils/imageCompressor';
import { ImagePlus, Loader2, Save, X } from 'lucide-react';

interface ManualBookFormProps {
  initialTitle?: string;
  onClose: () => void;
  onCreated: (book: BookDto, markedAsRead: boolean) => void;
}

export const ManualBookForm: React.FC<ManualBookFormProps> = ({
  initialTitle = '',
  onClose,
  onCreated,
}) => {
  const [title, setTitle] = useState(initialTitle);
  const [author, setAuthor] = useState('');
  const [isbn, setIsbn] = useState('');
  const [description, setDescription] = useState('');
  const [pageCount, setPageCount] = useState('320');
  const [publishYear, setPublishYear] = useState('2024');
  const [genresText, setGenresText] = useState('Fiction, Indie');
  const [coverFile, setCoverFile] = useState<File | null>(null);
  const [markAsRead, setMarkAsRead] = useState(true);
  const [dateRead, setDateRead] = useState('2026-08-15');
  const [userRating, setUserRating] = useState(5);

  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setSubmitting(true);

    try {
      let publicCoverUrl: string | undefined;

      // 1. Si el usuario adjuntó imagen, la comprimimos a WebP (<= 600x900px, < 150KB) y la subimos a S3
      if (coverFile) {
        const webpBlob = await compressCoverImageToWebp(coverFile);
        const presign = await requestCoverUploadUrl('image/webp', webpBlob.size);
        await uploadBinaryToS3(presign.uploadUrl, webpBlob, 'image/webp');
        publicCoverUrl = presign.publicCoverUrl;
      }

      const genres = genresText
        .split(',')
        .map((g) => g.trim())
        .filter(Boolean);

      // 2. Registramos el libro en el catálogo comunitario (con ISBN real o SYNTH-* automático)
      const created = await createCommunityBook({
        isbn: isbn.trim() || undefined,
        title: title.trim(),
        author: author.trim(),
        description: description.trim() || undefined,
        pageCount: Number(pageCount) || 250,
        publishYear: Number(publishYear) || undefined,
        genres: genres.length > 0 ? genres : ['Fiction'],
        coverUrl: publicCoverUrl,
        markAsRead: {
          enabled: markAsRead,
          dateRead,
          userRating,
        },
      });

      onCreated(created, markAsRead);
    } catch (err) {
      setError(
        err instanceof Error ? err.message : 'Error al guardar el libro'
      );
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/80 p-4 backdrop-blur-sm">
      <form
        onSubmit={handleSubmit}
        className="max-h-[90vh] w-full max-w-md space-y-3.5 overflow-y-auto rounded-3xl border border-slate-800 bg-slate-900 p-6 shadow-2xl"
      >
        <div className="flex items-center justify-between">
          <h3 className="text-lg font-bold text-white">
            Alta Manual en Catálogo Comunitario
          </h3>
          <button
            type="button"
            onClick={onClose}
            className="rounded-full p-1 text-slate-400 hover:bg-slate-800 hover:text-white"
          >
            <X className="h-5 w-5" />
          </button>
        </div>

        {error && (
          <div className="rounded-xl border border-rose-500/30 bg-rose-950/30 p-3 text-xs text-rose-300">
            {error}
          </div>
        )}

        <div>
          <label className="block text-xs font-semibold text-slate-300">
            Título *
          </label>
          <input
            type="text"
            required
            value={title}
            onChange={(e) => setTitle(e.target.value)}
            placeholder="Ej: Nuestra parte de noche"
            className="mt-1 w-full rounded-xl border border-slate-700 bg-slate-950 px-3 py-2 text-sm text-white"
          />
        </div>

        <div>
          <label className="block text-xs font-semibold text-slate-300">
            Autor(a) *
          </label>
          <input
            type="text"
            required
            value={author}
            onChange={(e) => setAuthor(e.target.value)}
            placeholder="Ej: Mariana Enriquez"
            className="mt-1 w-full rounded-xl border border-slate-700 bg-slate-950 px-3 py-2 text-sm text-white"
          />
        </div>

        <div className="grid grid-cols-2 gap-3">
          <div>
            <label className="block text-xs font-semibold text-slate-300">
              ISBN (Opcional)
            </label>
            <input
              type="text"
              value={isbn}
              onChange={(e) => setIsbn(e.target.value)}
              placeholder="Vacío = SYNTH-..."
              className="mt-1 w-full rounded-xl border border-slate-700 bg-slate-950 px-3 py-2 text-xs text-white"
            />
          </div>
          <div>
            <label className="block text-xs font-semibold text-slate-300">
              Páginas
            </label>
            <input
              type="number"
              min={1}
              value={pageCount}
              onChange={(e) => setPageCount(e.target.value)}
              className="mt-1 w-full rounded-xl border border-slate-700 bg-slate-950 px-3 py-2 text-xs text-white"
            />
          </div>
        </div>

        <div className="grid grid-cols-2 gap-3">
          <div>
            <label className="block text-xs font-semibold text-slate-300">
              Año Publicación
            </label>
            <input
              type="number"
              value={publishYear}
              onChange={(e) => setPublishYear(e.target.value)}
              className="mt-1 w-full rounded-xl border border-slate-700 bg-slate-950 px-3 py-2 text-xs text-white"
            />
          </div>
          <div>
            <label className="block text-xs font-semibold text-slate-300">
              Géneros (separados por coma)
            </label>
            <input
              type="text"
              value={genresText}
              onChange={(e) => setGenresText(e.target.value)}
              className="mt-1 w-full rounded-xl border border-slate-700 bg-slate-950 px-3 py-2 text-xs text-white"
            />
          </div>
        </div>

        <div>
          <label className="block text-xs font-semibold text-slate-300">
            Sinopsis / Descripción
          </label>
          <textarea
            rows={2}
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            className="mt-1 w-full rounded-xl border border-slate-700 bg-slate-950 px-3 py-2 text-xs text-white"
          />
        </div>

        {/* Portada con compresión WebP en cliente */}
        <div>
          <label className="flex cursor-pointer items-center justify-center gap-2 rounded-xl border border-dashed border-slate-700 bg-slate-950 py-2.5 text-xs font-semibold text-slate-300 hover:border-indigo-500">
            <ImagePlus className="h-4 w-4 text-indigo-400" />
            <span>
              {coverFile
                ? `Portada lista (${coverFile.name} -> se comprimirá a .webp)`
                : 'Subir portada (se optimiza a WebP < 150 KB)'}
            </span>
            <input
              type="file"
              accept="image/*"
              className="hidden"
              onChange={(e) => setCoverFile(e.target.files?.[0] || null)}
            />
          </label>
        </div>

        {/* Opción Marcar como Leído */}
        <div className="rounded-2xl border border-slate-800 bg-slate-950/70 p-3.5">
          <label className="flex items-center gap-2 text-xs font-semibold text-slate-200">
            <input
              type="checkbox"
              checked={markAsRead}
              onChange={(e) => setMarkAsRead(e.target.checked)}
              className="rounded border-slate-700 bg-slate-900 text-indigo-600"
            />
            Sumar a mis lecturas y recalcular mi Wrapped
          </label>

          {markAsRead && (
            <div className="mt-3 grid grid-cols-2 gap-3">
              <div>
                <label className="block text-[11px] text-slate-400">
                  Fecha de lectura
                </label>
                <input
                  type="date"
                  value={dateRead}
                  onChange={(e) => setDateRead(e.target.value)}
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-white"
                />
              </div>
              <div>
                <label className="block text-[11px] text-slate-400">
                  Tu calificación (1-5 ★)
                </label>
                <select
                  value={userRating}
                  onChange={(e) => setUserRating(Number(e.target.value))}
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-white"
                >
                  {[5, 4, 3, 2, 1].map((r) => (
                    <option key={r} value={r}>
                      {r} ★
                    </option>
                  ))}
                </select>
              </div>
            </div>
          )}
        </div>

        <button
          type="submit"
          disabled={submitting}
          className="flex w-full items-center justify-center gap-2 rounded-xl bg-indigo-600 py-3 text-sm font-bold text-white shadow-lg hover:bg-indigo-500 disabled:opacity-50"
        >
          {submitting ? (
            <>
              <Loader2 className="h-4 w-4 animate-spin" />
              Guardando en Catálogo Global...
            </>
          ) : (
            <>
              <Save className="h-4 w-4" />
              Guardar Libro
            </>
          )}
        </button>
      </form>
    </div>
  );
};

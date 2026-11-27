const USER_ID_STORAGE_KEY = 'rw_anonymous_user_id';

export function getOrCreateAnonymousUserId(): string {
  let uid = localStorage.getItem(USER_ID_STORAGE_KEY);
  if (!uid) {
    uid = crypto.randomUUID();
    localStorage.setItem(USER_ID_STORAGE_KEY, uid);
  }
  return uid;
}

export interface PresignedUrlRequest {
  fileName: string;
  fileSha256: string;
  fileSizeBytes: number;
  sourceFormat: 'GOODREADS' | 'STORYGRAPH';
}

export interface PresignedUrlResponse {
  jobId: string;
  uploadUrl: string;
  s3Key: string;
  expiresInSeconds: number;
  status: string;
}

export interface RowErrorDetail {
  rowNumber: number;
  rawIdentifier: string;
  reason: string;
}

export type ImportStatusType =
  | 'PENDING'
  | 'PROCESSING'
  | 'COMPLETED'
  | 'PARTIAL_SUCCESS'
  | 'FAILED';

export interface ImportJobStatusResponse {
  jobId: string;
  status: ImportStatusType;
  totalRows: number;
  processedRows: number;
  failedRows: number;
  progressPercentage: number;
  errors: RowErrorDetail[];
  createdAt: string;
  completedAt?: string;
}

export interface BookExtreme {
  title: string;
  author: string;
  pages: number;
  coverUrl?: string;
}

export interface WrappedPayload {
  userId: string;
  year: number;
  shareToken: string;
  summary: {
    totalBooks: number;
    totalPages: number;
    averagePagesPerDay: number;
    averageRatingGiven: number;
    longestBook?: BookExtreme;
    shortestBook?: BookExtreme;
  };
  seasonality: {
    topMonth: string;
    booksPerMonth: number[];
    longestStreakMonths: number;
  };
  preferences: {
    topGenres: Array<{ genre: string; count: number; percentage: number }>;
    topAuthors: Array<{ author: string; booksRead: number; totalPages: number }>;
  };
  archetype: {
    code: string;
    title: string;
    description: string;
  };
}

export interface BookDto {
  id: string;
  isbn13: string;
  title: string;
  author: string;
  description?: string;
  pageCount?: number;
  genres: string[];
  coverUrl?: string;
  publishYear?: number;
  needsEnrichment: boolean;
  source: string;
}

export interface CreateCommunityBookPayload {
  isbn?: string;
  title: string;
  author: string;
  description?: string;
  pageCount?: number;
  publishYear?: number;
  genres: string[];
  coverUrl?: string;
  markAsRead?: {
    enabled: boolean;
    dateRead: string;
    userRating: number;
  };
}

function getHeaders(extra: Record<string, string> = {}): Record<string, string> {
  return {
    'Content-Type': 'application/json',
    'X-User-Id': getOrCreateAnonymousUserId(),
    ...extra,
  };
}

export async function requestCsvPresignedUrl(
  payload: PresignedUrlRequest
): Promise<{ conflict: boolean; data: PresignedUrlResponse }> {
  const res = await fetch('/api/v1/imports/presigned-url', {
    method: 'POST',
    headers: getHeaders(),
    body: JSON.stringify(payload),
  });

  if (res.status === 201 || res.status === 409) {
    const data = (await res.json()) as PresignedUrlResponse;
    return { conflict: res.status === 409, data };
  }

  const errBody = await res.json().catch(() => ({ detail: res.statusText }));
  throw new Error(errBody.detail || 'Error solicitando permiso de subida');
}

export async function uploadBinaryToS3(
  uploadUrl: string,
  body: Blob | File,
  contentType: string
): Promise<void> {
  const res = await fetch(uploadUrl, {
    method: 'PUT',
    headers: { 'Content-Type': contentType },
    body,
  });
  if (!res.ok) {
    throw new Error(`Fallo al subir archivo directo a S3 (HTTP ${res.status})`);
  }
}

export async function fetchImportJobStatus(
  jobId: string
): Promise<ImportJobStatusResponse> {
  const res = await fetch(`/api/v1/imports/${jobId}/status`, {
    headers: getHeaders(),
  });
  if (!res.ok) {
    const errBody = await res.json().catch(() => ({ detail: res.statusText }));
    throw new Error(errBody.detail || 'No se pudo consultar el estado de la importación');
  }
  return (await res.json()) as ImportJobStatusResponse;
}

export async function fetchWrappedByYear(year: number): Promise<WrappedPayload> {
  const res = await fetch(`/api/v1/wrapped/${year}`, {
    headers: getHeaders(),
  });
  if (!res.ok) {
    const errBody = await res.json().catch(() => ({ detail: res.statusText }));
    throw new Error(errBody.detail || `No hay datos de Wrapped para el año ${year}`);
  }
  return (await res.json()) as WrappedPayload;
}

export async function fetchSharedWrapped(
  shareToken: string
): Promise<WrappedPayload> {
  const res = await fetch(`/api/v1/wrapped/shared/${shareToken}`);
  if (!res.ok) {
    throw new Error('El enlace compartido no existe o expiró');
  }
  return (await res.json()) as WrappedPayload;
}

export async function generateShareLink(
  year: number
): Promise<{ shareUrl: string; shareToken: string }> {
  const res = await fetch(`/api/v1/wrapped/${year}/share`, {
    method: 'POST',
    headers: getHeaders(),
  });
  if (!res.ok) {
    throw new Error('No se pudo generar el enlace público');
  }
  return (await res.json()) as { shareUrl: string; shareToken: string };
}

export async function searchCatalogBooks(query: string): Promise<BookDto[]> {
  const res = await fetch(
    `/api/v1/catalog/books/search?q=${encodeURIComponent(query)}`,
    { headers: getHeaders() }
  );
  if (!res.ok) {
    return [];
  }
  return (await res.json()) as BookDto[];
}

export async function requestCoverUploadUrl(
  contentType: string,
  fileSizeBytes: number
): Promise<{ uploadUrl: string; publicCoverUrl: string; expiresInSeconds: number }> {
  const res = await fetch('/api/v1/catalog/books/cover-upload-url', {
    method: 'POST',
    headers: getHeaders(),
    body: JSON.stringify({ contentType, fileSizeBytes }),
  });
  if (!res.ok) {
    throw new Error('No se pudo obtener URL prefirmada para la portada');
  }
  return await res.json();
}

export async function createCommunityBook(
  payload: CreateCommunityBookPayload
): Promise<BookDto> {
  const res = await fetch('/api/v1/catalog/books', {
    method: 'POST',
    headers: getHeaders(),
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    const err = await res.json().catch(() => ({ detail: res.statusText }));
    throw new Error(err.detail || 'Error al registrar el libro en el catálogo');
  }
  return (await res.json()) as BookDto;
}

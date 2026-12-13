const LEGACY_USER_ID_STORAGE_KEY = 'rw_anonymous_user_id';
const GUEST_SESSION_STORAGE_KEY = 'rw_guest_session_v1';
const SESSION_REFRESH_BUFFER_MS = 60_000;
const API_BASE_URL = (import.meta.env.VITE_API_BASE_URL ?? '').trim().replace(/\/+$/, '');

function apiUrl(path: string): string {
  if (!API_BASE_URL || /^https?:\/\//i.test(path)) {
    return path;
  }
  return `${API_BASE_URL}${path.startsWith('/') ? path : `/${path}`}`;
}

export interface GuestSession {
  userId: string;
  signedGuestId: string;
  token: string;
  expiresInSeconds: number;
  expiresAt: string;
}

export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  instance?: string;
  timestamp?: string;
  fieldErrors?: Record<string, string>;
}

export class ApiProblemError extends Error {
  readonly status: number;
  readonly title: string;
  readonly detail: string;
  readonly fieldErrors?: Record<string, string>;
  readonly instance?: string;
  readonly timestamp?: string;

  constructor(problem: ProblemDetail, fallbackStatus: number, fallbackMessage: string) {
    const detail = problem.detail || fallbackMessage;
    super(detail);
    this.name = 'ApiProblemError';
    this.status = problem.status ?? fallbackStatus;
    this.title = problem.title || 'Error en la solicitud';
    this.detail = detail;
    this.fieldErrors = problem.fieldErrors;
    this.instance = problem.instance;
    this.timestamp = problem.timestamp;
  }
}

let pendingSessionPromise: Promise<GuestSession | null> | null = null;

function readStoredGuestSession(): GuestSession | null {
  try {
    const raw = localStorage.getItem(GUEST_SESSION_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<GuestSession>;
    if (
      typeof parsed.userId === 'string' &&
      typeof parsed.signedGuestId === 'string' &&
      typeof parsed.token === 'string' &&
      typeof parsed.expiresAt === 'string'
    ) {
      return parsed as GuestSession;
    }
    return null;
  } catch {
    return null;
  }
}

function isSessionValid(session: GuestSession | null): session is GuestSession {
  if (!session) return false;
  const expiresAtMs = Date.parse(session.expiresAt);
  if (Number.isNaN(expiresAtMs)) return false;
  return expiresAtMs - Date.now() > SESSION_REFRESH_BUFFER_MS;
}

function saveGuestSession(session: GuestSession): void {
  try {
    localStorage.setItem(GUEST_SESSION_STORAGE_KEY, JSON.stringify(session));
    localStorage.setItem(LEGACY_USER_ID_STORAGE_KEY, session.userId);
  } catch {
    // Ignore storage quota / private mode failures
  }
}

export function getOrCreateAnonymousUserId(): string {
  const session = readStoredGuestSession();
  if (session?.userId) {
    return session.userId;
  }
  let uid = localStorage.getItem(LEGACY_USER_ID_STORAGE_KEY);
  if (!uid) {
    uid = crypto.randomUUID();
    localStorage.setItem(LEGACY_USER_ID_STORAGE_KEY, uid);
  }
  return uid;
}

export function getStoredGuestSession(): GuestSession | null {
  return readStoredGuestSession();
}

/**
 * Obtiene o renueva una sesión anónima firmada (JWT HS256 + signedGuestId) desde el backend.
 * Envía el UUID plano previo (si existe) en X-User-Id para conservar el historial del usuario
 * incluso cuando el JWT anterior expiró o cambió el secreto.
 */
export async function ensureGuestSession(
  forceRefresh = false
): Promise<GuestSession | null> {
  if (!forceRefresh) {
    const existing = readStoredGuestSession();
    if (isSessionValid(existing)) {
      return existing;
    }
  }

  if (pendingSessionPromise) {
    return pendingSessionPromise;
  }

  pendingSessionPromise = (async () => {
    try {
      const existingUserId =
        readStoredGuestSession()?.userId ||
        localStorage.getItem(LEGACY_USER_ID_STORAGE_KEY) ||
        undefined;

      const headers: Record<string, string> = {};
      if (existingUserId) {
        headers['X-User-Id'] = existingUserId;
      }

      const res = await fetch(apiUrl('/api/v1/auth/guest-session'), {
        method: 'POST',
        headers,
      });

      if (!res.ok) {
        return null;
      }

      const session = (await res.json()) as GuestSession;
      saveGuestSession(session);
      return session;
    } catch {
      return null;
    } finally {
      pendingSessionPromise = null;
    }
  })();

  return pendingSessionPromise;
}

export interface PresignedUrlRequest {
  fileName: string;
  fileSha256: string;
  fileSizeBytes: number;
  sourceFormat: 'GOODREADS' | 'STORYGRAPH' | 'AUTO';
}

export interface PresignedUrlResponse {
  jobId: string;
  uploadUrl: string | null;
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
  completedAt?: string | null;
}

export interface BookExtreme {
  title: string;
  author: string;
  pages: number;
  coverUrl?: string | null;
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
    longestBook?: BookExtreme | null;
    shortestBook?: BookExtreme | null;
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
  description?: string | null;
  pageCount?: number | null;
  genres: string[];
  coverUrl?: string | null;
  publishYear?: number | null;
  needsEnrichment: boolean;
  source: string;
  createdByUserId?: string | null;
  createdAt?: string;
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

async function buildAuthHeaders(
  extra: Record<string, string> = {},
  forceRefresh = false
): Promise<Record<string, string>> {
  const session = await ensureGuestSession(forceRefresh);
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...extra,
  };

  if (session) {
    headers['Authorization'] = `Bearer ${session.token}`;
    headers['X-User-Id'] = session.signedGuestId;
  } else {
    headers['X-User-Id'] = getOrCreateAnonymousUserId();
  }

  return headers;
}

async function authenticatedFetch(
  url: string,
  init: RequestInit = {}
): Promise<Response> {
  const targetUrl = apiUrl(url);
  const extraHeaders = (init.headers as Record<string, string> | undefined) ?? {};
  const headers = await buildAuthHeaders(extraHeaders, false);
  const firstRes = await fetch(targetUrl, { ...init, headers });

  if (firstRes.status !== 401) {
    return firstRes;
  }

  // Si el JWT expiró o fue rechazado, renovamos la sesión firmada y reintentamos una vez.
  const refreshed = await ensureGuestSession(true);
  if (!refreshed) {
    return firstRes;
  }

  const retryHeaders = await buildAuthHeaders(extraHeaders, false);
  return fetch(targetUrl, { ...init, headers: retryHeaders });
}

async function parseApiError(
  res: Response,
  fallbackMessage: string
): Promise<ApiProblemError> {
  let problem: ProblemDetail = {};
  try {
    const contentType = res.headers.get('content-type') || '';
    if (
      contentType.includes('application/problem+json') ||
      contentType.includes('application/json')
    ) {
      problem = (await res.json()) as ProblemDetail;
    } else {
      const text = await res.text();
      if (text) {
        problem = { detail: text };
      }
    }
  } catch {
    problem = { detail: res.statusText || fallbackMessage };
  }

  return new ApiProblemError(problem, res.status, fallbackMessage);
}

export async function requestCsvPresignedUrl(
  payload: PresignedUrlRequest
): Promise<{ conflict: boolean; data: PresignedUrlResponse }> {
  const res = await authenticatedFetch('/api/v1/imports/presigned-url', {
    method: 'POST',
    body: JSON.stringify(payload),
  });

  if (res.status === 201 || res.status === 409) {
    const data = (await res.json()) as PresignedUrlResponse;
    return { conflict: res.status === 409, data };
  }

  throw await parseApiError(res, 'Error solicitando permiso de subida');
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
  const res = await authenticatedFetch(`/api/v1/imports/${jobId}/status`);
  if (!res.ok) {
    throw await parseApiError(
      res,
      'No se pudo consultar el estado de la importación'
    );
  }
  return (await res.json()) as ImportJobStatusResponse;
}

export async function fetchWrappedByYear(year: number): Promise<WrappedPayload> {
  const res = await authenticatedFetch(`/api/v1/wrapped/${year}`);
  if (!res.ok) {
    throw await parseApiError(
      res,
      `No hay datos de Wrapped para el año ${year}`
    );
  }
  return (await res.json()) as WrappedPayload;
}

export async function fetchSharedWrapped(
  shareToken: string
): Promise<WrappedPayload> {
  const res = await fetch(
    apiUrl(`/api/v1/wrapped/shared/${encodeURIComponent(shareToken)}`)
  );
  if (!res.ok) {
    throw await parseApiError(
      res,
      'El enlace compartido no existe o expiró'
    );
  }
  return (await res.json()) as WrappedPayload;
}

export async function generateShareLink(
  year: number
): Promise<{ shareUrl: string; shareToken: string }> {
  const res = await authenticatedFetch(`/api/v1/wrapped/${year}/share`, {
    method: 'POST',
  });
  if (!res.ok) {
    throw await parseApiError(res, 'No se pudo generar el enlace público');
  }
  return (await res.json()) as { shareUrl: string; shareToken: string };
}

export async function searchCatalogBooks(query: string): Promise<BookDto[]> {
  const res = await authenticatedFetch(
    `/api/v1/catalog/books/search?q=${encodeURIComponent(query)}`
  );
  if (!res.ok) {
    throw await parseApiError(res, 'Error buscando libros en el catálogo');
  }
  return (await res.json()) as BookDto[];
}

export async function requestCoverUploadUrl(
  contentType: string,
  fileSizeBytes: number,
  bookId?: string
): Promise<{ uploadUrl: string; publicCoverUrl: string; expiresInSeconds: number }> {
  const res = await authenticatedFetch('/api/v1/catalog/books/cover-upload-url', {
    method: 'POST',
    body: JSON.stringify({
      ...(bookId ? { bookId } : {}),
      contentType,
      fileSizeBytes,
    }),
  });
  if (!res.ok) {
    throw await parseApiError(
      res,
      'No se pudo obtener URL prefirmada para la portada'
    );
  }
  return await res.json();
}

export async function createCommunityBook(
  payload: CreateCommunityBookPayload
): Promise<BookDto> {
  const res = await authenticatedFetch('/api/v1/catalog/books', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
  if (!res.ok) {
    throw await parseApiError(
      res,
      'Error al registrar el libro en el catálogo'
    );
  }
  return (await res.json()) as BookDto;
}

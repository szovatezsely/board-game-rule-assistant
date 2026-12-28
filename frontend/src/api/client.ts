import type {
  ApiErrorBody,
  ChatMessage,
  GameDetail,
  GameSummary,
  Narration,
  ServiceStatus,
  Session,
} from './types'

/**
 * Same-origin API base. Vite proxies `/api` in development, and deployed the
 * backend serves the frontend itself, so no environment-specific host ever has
 * to be configured.
 */
const BASE = '/api'

/** Carries the backend's Hungarian message so views can show it verbatim. */
export class ApiError extends Error {
  constructor(
    message: string,
    readonly code: string,
    readonly status: number,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

async function toApiError(response: Response): Promise<ApiError> {
  let body: Partial<ApiErrorBody> = {}
  try {
    body = (await response.json()) as ApiErrorBody
  } catch {
    // A proxy timeout or nginx error page is not JSON; fall through to a generic message.
  }
  return new ApiError(
    body.message ?? `A kérés nem sikerült (HTTP ${response.status}).`,
    body.code ?? 'UNKNOWN',
    response.status,
  )
}

/** Called when the session has expired, so the app can show the login page. */
let onUnauthorized: (() => void) | null = null

export function setUnauthorizedHandler(handler: () => void) {
  onUnauthorized = handler
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  let response: Response
  try {
    response = await fetch(`${BASE}${path}`, { credentials: 'same-origin', ...init })
  } catch {
    throw new ApiError(
      'A kiszolgáló nem érhető el. Ellenőrizd az internetkapcsolatot, majd próbáld újra.',
      'NETWORK_ERROR',
      0,
    )
  }
  if (!response.ok) {
    const error = await toApiError(response)
    if (error.code === 'AUTH_REQUIRED') onUnauthorized?.()
    throw error
  }
  if (response.status === 204) return undefined as T
  return (await response.json()) as T
}

export const api = {
  session: () => request<Session>('/auth/session'),

  login: (password: string) =>
    request<Session>('/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password }),
    }),

  logout: () => request<Session>('/auth/logout', { method: 'POST' }),

  status: () => request<ServiceStatus>('/status'),

  listGames: () => request<GameSummary[]>('/games'),

  getGame: (id: string) => request<GameDetail>(`/games/${id}`),

  /**
   * A rulebook is uploaded in three steps, one page per request, because the
   * server accepts at most a few megabytes per request: start an upload, send
   * every page, then finish it, which creates the game.
   */
  startUpload: () => request<{ id: string }>('/uploads', { method: 'POST' }),

  uploadPage: (uploadId: string, pageNumber: number, image: Blob, fileName: string) =>
    request<void>(`/uploads/${uploadId}/pages/${pageNumber}`, {
      method: 'PUT',
      headers: {
        'Content-Type': image.type || 'image/jpeg',
        'X-File-Name': encodeURIComponent(fileName),
      },
      body: image,
    }),

  /** `title` is optional — when omitted, the backend reads the game's name off the pages itself. */
  finishUpload: (uploadId: string, pageCount: number, title?: string) =>
    request<GameSummary>('/games', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ uploadId, pageCount, title: title?.trim() || null }),
    }),

  retry: (id: string) => request<GameSummary>(`/games/${id}/retry`, { method: "POST" }),

  /** Re-reads every page from its stored image. One Groq call per page. */
  rescan: (id: string) => request<GameSummary>(`/games/${id}/rescan`, { method: "POST" }),

  regenerateSummary: (id: string) =>
    request<GameSummary>(`/games/${id}/summary/regenerate`, { method: 'POST' }),

  deleteGame: (id: string) => request<void>(`/games/${id}`, { method: 'DELETE' }),

  chatHistory: (id: string) => request<ChatMessage[]>(`/games/${id}/chat`),

  ask: (id: string, question: string) =>
    request<ChatMessage>(`/games/${id}/chat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ question }),
    }),

  clearChat: (id: string) => request<void>(`/games/${id}/chat`, { method: 'DELETE' }),

  coverUrl: (id: string) => `${BASE}/games/${id}/cover`,

  /** Where the narration stands, without starting anything. Polled while it is recorded. */
  narration: (id: string) => request<Narration>(`/games/${id}/summary/audio`),

  /**
   * Returns a link to the narration when it exists for the current summary,
   * and otherwise starts recording it in the background (status `PENDING`).
   */
  requestNarration: (id: string) =>
    request<Narration>(`/games/${id}/summary/audio`, { method: 'POST' }),
}

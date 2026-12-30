import type { ApiResponse } from "./types"

const ACCESS_TOKEN_KEY = "calvera.accessToken"
const REFRESH_TOKEN_KEY = "calvera.refreshToken"
const SESSION_ID_KEY = "calvera.sessionId"
const API_URL = import.meta.env.VITE_API_URL?.replace(/\/$/, "")
  ?? (import.meta.env.DEV ? "http://localhost:8080" : "")

export function apiUrl(path: string) {
  return `${API_URL}${path.startsWith("/") ? path : `/${path}`}`
}

export const auth = {
  get accessToken() {
    return localStorage.getItem(ACCESS_TOKEN_KEY)
  },
  get refreshToken() {
    return localStorage.getItem(REFRESH_TOKEN_KEY)
  },
  isAuthenticated() {
    return Boolean(localStorage.getItem(ACCESS_TOKEN_KEY))
  },
  store(accessToken: string, refreshToken: string) {
    localStorage.setItem(SESSION_ID_KEY, crypto.randomUUID())
    storeTokens(accessToken, refreshToken)
  },
  clear() {
    localStorage.removeItem(SESSION_ID_KEY)
    localStorage.removeItem(ACCESS_TOKEN_KEY)
    localStorage.removeItem(REFRESH_TOKEN_KEY)
  },
}

export class ApiError extends Error {
  status: number
  constructor(status: number, message: string) {
    super(message)
    this.status = status
  }
}

function storeTokens(accessToken: string, refreshToken: string) {
  localStorage.setItem(ACCESS_TOKEN_KEY, accessToken)
  localStorage.setItem(REFRESH_TOKEN_KEY, refreshToken)
}

type SessionId = string | null
let pendingRefresh: { sessionId: SessionId; refreshToken: string | null; promise: Promise<boolean> } | undefined

function sessionMatches(sessionId: SessionId) {
  return Boolean(auth.accessToken) && localStorage.getItem(SESSION_ID_KEY) === sessionId
}

async function refreshTokens(sessionId: SessionId, refreshToken: string | null): Promise<boolean> {
  if (!refreshToken) return false
  try {
    const response = await fetch(apiUrl("/api/auth/refresh"), {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ refreshToken }),
    })
    if (!response.ok) return false
    const body = (await response.json().catch(() => null)) as ApiResponse<{
      accessToken: string
      refreshToken: string
    }> | null
    if (!body?.success || !body.data) return false
    if (!sessionMatches(sessionId) || auth.refreshToken !== refreshToken) return false
    storeTokens(body.data.accessToken, body.data.refreshToken)
    return true
  } catch {
    return false
  }
}

async function authenticatedFetch(path: string, init?: RequestInit): Promise<Response> {
  const sessionId = localStorage.getItem(SESSION_ID_KEY)
  const headers = new Headers(init?.headers)
  const token = auth.accessToken
  if (token) headers.set("Authorization", `Bearer ${token}`)

  const response = await fetch(apiUrl(path), { ...init, headers })
  if (token && !sessionMatches(sessionId)) throw new ApiError(401, "Session changed")
  if (response.status !== 401) return response

  if (token && auth.accessToken === token) {
    const refreshToken = auth.refreshToken
    if (pendingRefresh?.sessionId !== sessionId || pendingRefresh?.refreshToken !== refreshToken) {
      const promise = refreshTokens(sessionId, refreshToken).finally(() => {
        if (pendingRefresh?.promise === promise) pendingRefresh = undefined
      })
      pendingRefresh = { sessionId, refreshToken, promise }
    }
    await pendingRefresh.promise
    if (!sessionMatches(sessionId)) throw new ApiError(401, "Session changed")
  }

  const currentToken = auth.accessToken
  if (token && currentToken && currentToken !== token) {
    headers.set("Authorization", `Bearer ${currentToken}`)
    const retry = await fetch(apiUrl(path), { ...init, headers })
    if (!sessionMatches(sessionId)) throw new ApiError(401, "Session changed")
    if (retry.status !== 401) return retry
    if (auth.accessToken !== currentToken) throw new ApiError(401, "Session changed")
  } else if (!token && currentToken) {
    throw new ApiError(401, "Session changed")
  }
  auth.clear()
  window.location.assign("/login")
  throw new ApiError(401, "Session expired")
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers)
  if (init?.body) headers.set("Content-Type", "application/json")
  const response = await authenticatedFetch(path, { ...init, headers })

  if (response.status === 204) return undefined as T

  const body = (await response.json().catch(() => null)) as ApiResponse<T> | null

  if (!response.ok || !body?.success) {
    throw new ApiError(response.status, body?.message ?? `Request failed (${response.status})`)
  }

  return body.data as T
}

export const api = {
  get: <T>(path: string, signal?: AbortSignal) => request<T>(path, { signal }),
  stream: (path: string, signal: AbortSignal) =>
    authenticatedFetch(path, { headers: { Accept: "text/event-stream" }, signal }),
  post: <T>(path: string, data: unknown) =>
    request<T>(path, { method: "POST", body: JSON.stringify(data) }),
  patch: <T>(path: string, data: unknown) =>
    request<T>(path, { method: "PATCH", body: JSON.stringify(data) }),
  put: <T>(path: string, data: unknown) =>
    request<T>(path, { method: "PUT", body: JSON.stringify(data) }),
  delete: <T>(path: string) => request<T>(path, { method: "DELETE" }),
}

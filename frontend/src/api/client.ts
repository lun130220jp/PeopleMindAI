/**
 * Minimal API client. The access token lives in this module's memory only: never localStorage,
 * sessionStorage or cookies, so a reload means a new login (no refresh token by design).
 */
export interface Problem {
  status: number;
  title?: string;
  detail?: string;
  errorCode?: string;
  traceId?: string;
  violations?: { field: string; code: string }[];
}

export class ApiError extends Error {
  readonly status: number;
  readonly errorCode?: string;
  readonly traceId?: string;
  readonly violations: { field: string; code: string }[];

  constructor(problem: Problem) {
    super(problem.detail || problem.title || `HTTP ${problem.status}`);
    this.name = 'ApiError';
    this.status = problem.status;
    this.errorCode = problem.errorCode;
    this.traceId = problem.traceId;
    this.violations = problem.violations ?? [];
  }

  get forbidden(): boolean {
    return this.status === 403;
  }
}

let accessToken: string | null = null;
let unauthorizedHandler: (() => void) | null = null;

export function setAccessToken(token: string | null): void {
  accessToken = token;
}

export function getAccessToken(): string | null {
  return accessToken;
}

/** Called once by the AuthProvider: any 401 on an authenticated call drops the session (re-login). */
export function onUnauthorized(handler: (() => void) | null): void {
  unauthorizedHandler = handler;
}

export function handleUnauthorized(): void {
  accessToken = null;
  unauthorizedHandler?.();
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  body?: unknown;
  headers?: Record<string, string>;
  idempotencyKey?: string;
  signal?: AbortSignal;
  /** Login is the only call made without a token. */
  anonymous?: boolean;
}

export async function parseProblem(res: Response): Promise<Problem> {
  let body: Partial<Problem> = {};
  try {
    const text = await res.text();
    if (text) body = JSON.parse(text) as Partial<Problem>;
  } catch {
    body = {};
  }
  return {
    status: res.status,
    title: typeof body.title === 'string' ? body.title : undefined,
    detail: typeof body.detail === 'string' ? body.detail : undefined,
    errorCode: typeof body.errorCode === 'string' ? body.errorCode : undefined,
    traceId: typeof body.traceId === 'string' ? body.traceId : undefined,
    violations: Array.isArray(body.violations) ? body.violations : undefined,
  };
}

export function authHeaders(extra: Record<string, string> = {}): Record<string, string> {
  const h: Record<string, string> = { ...extra };
  if (accessToken) h.Authorization = `Bearer ${accessToken}`;
  return h;
}

async function send(path: string, opts: RequestOptions): Promise<Response> {
  const headers: Record<string, string> = opts.anonymous ? { ...opts.headers } : authHeaders(opts.headers);
  let body: BodyInit | undefined;
  if (opts.body instanceof FormData) {
    body = opts.body;
  } else if (opts.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(opts.body);
  }
  if (opts.idempotencyKey) headers['Idempotency-Key'] = opts.idempotencyKey;
  headers.Accept = headers.Accept ?? 'application/json';
  const res = await fetch(path, { method: opts.method ?? 'GET', headers, body, signal: opts.signal });
  if (res.status === 401 && !opts.anonymous) handleUnauthorized();
  if (!res.ok) throw new ApiError(await parseProblem(res));
  return res;
}

export async function api<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  const res = await send(path, opts);
  if (res.status === 204) return undefined as T;
  const text = await res.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

/** Authenticated binary download (PDF, original document) without exposing the token in a URL. */
export async function download(path: string, fallbackName: string): Promise<void> {
  const res = await send(path, { headers: { Accept: '*/*' } });
  const blob = await res.blob();
  const disposition = res.headers.get('Content-Disposition') ?? '';
  const match = /filename\*?=(?:UTF-8'')?"?([^";]+)"?/i.exec(disposition);
  const name = match?.[1] ? decodeURIComponent(match[1]) : fallbackName;
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export function newIdempotencyKey(): string {
  return crypto.randomUUID();
}

export interface Page<T> {
  items: T[];
  page: number;
  size: number;
  totalElements: number;
}

import type { ApiErrorBody } from './types';
import { getAccessToken, markExpired } from '../lib/session';
import * as sessionModule from '../lib/session';


/** Thrown for every failed request. Never leaks internals: the message shown
 *  to the user is the server's safe message, and `request_id` enables support
 *  correlation (docs/security-controls.md §3). */
export class ApiError extends Error {
  constructor(
    /** HTTP status; 0 means the network itself failed. */
    public readonly status: number,
    public readonly code: string,
    message: string,
    public readonly requestId?: string,
    public readonly field?: string,
    /** Retry-After value from a 429, in seconds (docs/api.md §1). */
    public readonly retryAfter?: number,
  ) {
    super(message);
    this.name = 'ApiError';
  }
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'DELETE';
  body?: unknown;
  /**
   * Explicit bearer token. Usually omitted: the client attaches the in-memory
   * session token automatically (lib/session.ts).
   */
  token?: string | null;
  /** Required for every money-moving POST (docs/transaction-state-machine.md §5). */
  idempotencyKey?: string;
  /** Short-lived transaction authorization token (docs/api.md §1/§4). */
  pinToken?: string;
  /** One-time code for high-value transfers, sent alongside Pin-Token. */
  otpCode?: string;
  headers?: Record<string, string>;
  /**
   * Multipart body (e.g. KYC document upload). When provided, `body` is
   * ignored and no Content-Type is set — the browser adds the boundary.
   */
  formData?: FormData;
  /** Internal: this request already retried once after a token refresh. */
  isRetry?: boolean;
}

const BASE: string = import.meta.env.VITE_API_BASE_URL ?? '/v1';
const CORE_API_NOT_RUNNING =
  'Core API not running. Start the Core API service or set VITE_API_PROXY to a live endpoint before using the app.';

export async function apiRequest<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  const {
    method = 'GET',
    body,
    token,
    idempotencyKey,
    pinToken,
    otpCode,
    headers,
    formData,
    isRetry,
  } = opts;
  const h: Record<string, string> = { ...headers };
  if (formData === undefined && body !== undefined) h['Content-Type'] = 'application/json';
  // Explicit token wins; otherwise the in-memory session token is attached.
  const bearer = token ?? getAccessToken();
  if (bearer) h['Authorization'] = `Bearer ${bearer}`;
  if (idempotencyKey) h['Idempotency-Key'] = idempotencyKey;
  if (pinToken) h['Pin-Token'] = pinToken;
  if (otpCode) h['Otp-Code'] = otpCode;

  let res: Response;
  try {
    res = await fetch(`${BASE}${path}`, {
      method,
      headers: h,
      body: formData ?? (body !== undefined ? JSON.stringify(body) : undefined),
    });
  } catch {
    throw new ApiError(0, 'core_api_unavailable', CORE_API_NOT_RUNNING);
  }

  if (res.status === 401 && !isRetry) {
    // The session token is invalid or expired. Refresh once (POST
    // /auth/refresh with the in-memory refresh token, docs/api.md §1); on
    // success replay the original request with the fresh token. Session
    // expiry is surfaced via the session store so the user is returned to
    // login with a safe message (docs/ux-flows.md §2).
    const refreshed = await tryRefresh();
    if (refreshed) {
      return apiRequest<T>(path, { ...opts, token: refreshed, isRetry: true });
    }
    markExpired();
  }

  if (!res.ok) {
    const problem = (await res.json().catch(() => null)) as ApiErrorBody | null;
    const err = problem?.error;
    const retryAfterHeader = res.headers.get('Retry-After');
    const retryAfter = retryAfterHeader ? Number(retryAfterHeader) : undefined;
    // A 404 with the API's own error body is a real "not found" (an unknown wallet, a revoked
    // link). Only a bare 404 (no API behind the proxy) or a gateway error means the Core API
    // is not reachable. A 503 from the API itself (ledger down) keeps its own message.
    const coreApiUnavailable =
      ((res.status === 404 || res.status === 503) && !err) || res.status === 502 || res.status === 504;
    throw new ApiError(
      res.status,
      coreApiUnavailable ? 'core_api_unavailable' : err?.code ?? 'unknown_error',
      coreApiUnavailable ? CORE_API_NOT_RUNNING : err?.message ?? `Request failed (${res.status})`,
      err?.request_id,
      err?.field,
      Number.isFinite(retryAfter) ? retryAfter : undefined,
    );
  }
  return (await res.json()) as T;
}

/** One in-flight refresh at a time; concurrent 401s wait for it. */
let refreshInFlight: Promise<string | null> | null = null;

async function tryRefresh(): Promise<string | null> {
  if (refreshInFlight) return refreshInFlight;
  refreshInFlight = doRefresh().finally(() => {
    refreshInFlight = null;
  });
  return refreshInFlight;
}

async function doRefresh(): Promise<string | null> {
  // Read the in-memory session without the api client (no token header —
  // /auth/refresh authenticates with the refresh token in the body).
  const { getSession, signIn, signOut } = sessionModule;
  const s = getSession();
  if (s.kind !== 'signedIn') return null;
  const { refresh_token } = s.tokens;
  try {
    const res = await fetch(`${BASE}/auth/refresh`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refresh_token } satisfies { refresh_token: string }),
    });
    if (!res.ok) return null;
    const body = (await res.json()) as { access_token: string; refresh_token?: string };
    // Rotate the refresh token when the server issued a new one.
    signIn(s.identity, {
      access_token: body.access_token,
      refresh_token: body.refresh_token ?? refresh_token,
    });
    return body.access_token;
  } catch {
    signOut();
    return null;
  }
}

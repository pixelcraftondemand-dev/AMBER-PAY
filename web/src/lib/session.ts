import { useSyncExternalStore } from 'react';
import type { AuthTokens } from '../api/types';

/**
 * In-memory auth session (docs/authentication.md §3, client half).
 *
 * Deliberate decisions:
 * - Tokens live in memory ONLY. localStorage/IndexedDB persistence is an
 *   XSS-sensitive decision deferred to the Core API rollout — losing the tab
 *   is acceptable; leaking tokens via XSS is not (docs/security-controls.md).
 * - `expired` is a distinct state from `signedOut`: session expiry returns the
 *   user to login preserving the intended destination (docs/ux-flows.md §2).
 */

export type SessionState =
  | { kind: 'loading' } // initial tab load — nothing restored yet
  | { kind: 'signedOut' }
  | { kind: 'expired' } // previous session ended; login can explain why
  | { kind: 'signedIn'; identity: Identity; tokens: AuthTokens };

/** Minimal verified-claims shape carried by the access token (types.ts). */
export interface Identity {
  sub: string;
  email?: string;
  name?: string;
  exp?: number;
}

let state: SessionState = { kind: 'loading' };

const listeners = new Set<() => void>();

function set(next: SessionState) {
  state = next;
  for (const l of listeners) l();
}

function subscribe(l: () => void) {
  listeners.add(l);
  return () => listeners.delete(l);
}

/** React binding. Screens re-render when the session changes. */
export function useSession(): SessionState {
  return useSyncExternalStore(subscribe, () => state);
}

/** Non-reactive read for api client / helpers. */
export function getSession(): SessionState {
  return state;
}

/** Bearer token for the api client, or null when signed out. */
export function getAccessToken(): string | null {
  return state.kind === 'signedIn' ? state.tokens.access_token : null;
}

export function signIn(identity: Identity, tokens: AuthTokens): void {
  set({ kind: 'signedIn', identity, tokens });
}

export function signOut(): void {
  set({ kind: 'signedOut' });
}

/** Session expiry (401 from refresh too): distinct, explainable state. */
export function markExpired(): void {
  set({ kind: 'expired' });
}

/**
 * Parse the access token's payload for display-only identity claims. No
 * signature check — that is the server's job; the client only renders what
 * the token carries (docs/authentication.md §2).
 */
export function identityFromAccessToken(jwt: string): Identity | null {
  try {
    const [, payload] = jwt.split('.');
    if (!payload) return null;
    const b64 = payload.replace(/-/g, '+').replace(/_/g, '/');
    const json = atob(b64.padEnd(Math.ceil(b64.length / 4) * 4, '='));
    const claims = JSON.parse(json) as Record<string, unknown>;
    if (typeof claims.sub !== 'string') return null;
    return {
      sub: claims.sub,
      email: typeof claims.email === 'string' ? claims.email : undefined,
      name: typeof claims.name === 'string' ? claims.name : undefined,
      exp: typeof claims.exp === 'number' ? claims.exp : undefined,
    };
  } catch {
    return null;
  }
}

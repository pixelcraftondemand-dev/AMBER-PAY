import { act, renderHook } from '@testing-library/react';
import { beforeEach, describe, expect, it } from 'vitest';
import {
  getAccessToken,
  getSession,
  identityFromAccessToken,
  markExpired,
  signIn,
  signOut,
  useSession,
} from '../session';

/** Minimal unsigned JWT-shaped token with the given claims. */
function fakeJwt(claims: Record<string, unknown>): string {
  const b64 = (obj: unknown) =>
    btoa(JSON.stringify(obj)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${b64({ alg: 'none' })}.${b64(claims)}.sig`;
}

beforeEach(() => {
  // Start every test from a clean signed-out state.
  if (getSession().kind === 'signedIn') signOut();
  else if (getSession().kind === 'expired') signOut();
});

describe('session store — transitions', () => {
  it('starts in loading and moves through signedIn → expired → signedIn', () => {
    expect(getSession().kind).toBe('loading');
    const tokens = { access_token: fakeJwt({ sub: 'u1' }), refresh_token: 'r' };
    act(() => signIn({ sub: 'u1' }, tokens));
    expect(getSession().kind).toBe('signedIn');
    expect(getAccessToken()).toBe(tokens.access_token);

    act(() => markExpired());
    expect(getSession().kind).toBe('expired');
    expect(getAccessToken()).toBeNull();

    act(() => signIn({ sub: 'u1' }, tokens));
    expect(getSession().kind).toBe('signedIn');
  });

  it('signOut clears the tokens entirely', () => {
    act(() => signIn({ sub: 'u1' }, { access_token: fakeJwt({ sub: 'u1' }), refresh_token: 'r' }));
    act(() => signOut());
    expect(getSession().kind).toBe('signedOut');
    expect(getAccessToken()).toBeNull();
  });

  it('notifies subscribers on every transition', () => {
    const { result } = renderHook(() => useSession());
    const tokens = { access_token: fakeJwt({ sub: 'u2' }), refresh_token: 'r' };
    act(() => signIn({ sub: 'u2' }, tokens));
    expect(result.current.kind).toBe('signedIn');
    act(() => markExpired());
    expect(result.current.kind).toBe('expired');
  });
});

describe('identityFromAccessToken', () => {
  it('extracts display claims from the payload', () => {
    const jwt = fakeJwt({ sub: 'user-9', email: 'a@b.c', name: 'Aminata', exp: 123 });
    expect(identityFromAccessToken(jwt)).toEqual({
      sub: 'user-9',
      email: 'a@b.c',
      name: 'Aminata',
      exp: 123,
    });
  });

  it('returns null for garbage tokens', () => {
    expect(identityFromAccessToken('not-a-jwt')).toBeNull();
    expect(identityFromAccessToken('a.b.c')).toBeNull();
  });
});

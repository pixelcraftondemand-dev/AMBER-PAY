import { useState } from 'react';
import { Navigate, useLocation, useNavigate } from 'react-router-dom';
import { apiRequest, ApiError } from '../api/client';
import { useAuth } from '../lib/AuthContext';
import type { StoredSession } from '../lib/auth-session';

interface OtpResponse {
  sent: boolean;
  expires_in: number;
  dev_code?: string;
}

interface TokenPair {
  access_token: string;
  refresh_token: string;
  expires_in: number;
}

export function SignIn() {
  const { authenticated, signIn } = useAuth();
  const location = useLocation();
  const navigate = useNavigate();
  const [email, setEmail] = useState('');
  const [code, setCode] = useState('');
  const [sent, setSent] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  if (authenticated) {
    const redirect = (location.state as { from?: string } | null)?.from ?? '/home';
    return <Navigate to={redirect} replace />;
  }

  async function requestCode() {
    setBusy(true);
    setError(null);
    try {
      await apiRequest<OtpResponse>('/auth/otp/request', {
        method: 'POST',
        body: { email: email.trim(), purpose: 'sign_in' },
        token: null,
      });
      setSent(true);
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not request a sign-in code.');
    } finally {
      setBusy(false);
    }
  }

  async function verifyCode() {
    setBusy(true);
    setError(null);
    try {
      const pair = await apiRequest<TokenPair>('/auth/otp/verify', {
        method: 'POST',
        body: { email: email.trim(), purpose: 'sign_in', code: code.trim() },
        token: null,
      });
      const session: StoredSession = {
        accessToken: pair.access_token,
        refreshToken: pair.refresh_token,
        expiresIn: pair.expires_in,
      };
      signIn(session);
      const redirect = (location.state as { from?: string } | null)?.from ?? '/home';
      navigate(redirect, { replace: true });
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not verify the sign-in code.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="app-shell" style={{ display: 'grid', placeItems: 'center' }}>
      <section className="card-flat" style={{ width: 'min(420px, calc(100vw - 32px))', padding: 24 }}>
        <h1>Sign in to AmberPay</h1>
        {!sent ? (
          <>
            <label>
              Email
              <input
                type="email"
                value={email}
                onChange={(event) => setEmail(event.target.value)}
                autoComplete="email"
              />
            </label>
            {error && <p className="form-error" role="alert">{error}</p>}
            <button className="button" type="button" disabled={busy || !email.trim()} onClick={() => void requestCode()}>
              Send sign-in code
            </button>
          </>
        ) : (
          <>
            <p className="muted">Enter the code sent to {email.trim()}.</p>
            <label>
              Sign-in code
              <input
                value={code}
                onChange={(event) => setCode(event.target.value)}
                inputMode="numeric"
                autoComplete="one-time-code"
                maxLength={6}
              />
            </label>
            {error && <p className="form-error" role="alert">{error}</p>}
            <button className="button" type="button" disabled={busy || code.trim().length !== 6} onClick={() => void verifyCode()}>
              Verify and sign in
            </button>
            <button className="link" type="button" onClick={() => setSent(false)}>Use another email</button>
          </>
        )}
      </section>
    </main>
  );
}

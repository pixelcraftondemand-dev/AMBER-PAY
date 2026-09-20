import { useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ApiError } from '../api/client';
import { login, verifyOtp } from '../api/auth';
import { identityFromAccessToken, signIn } from '../lib/session';

/**
 * Login + optional MFA step (docs/ux-flows.md §3.1, docs/api.md §1). Safe
 * failure message only — no account-existence disclosure. On success the
 * access token's display claims are read into the session store; routing
 * continues to the originally intended destination.
 */
export function Login({
  /** Rendered inside the session gate after expiry, with an explanation. */
  expired = false,
  nextPath = '/home',
  onSignedIn,
}: {
  expired?: boolean;
  nextPath?: string;
  onSignedIn?: () => void;
}) {
  const navigate = useNavigate();
  const [step, setStep] = useState<'credentials' | 'mfa'>('credentials');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [otp, setOtp] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const emailValid = /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim());

  const submitCredentials = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      const res = await login({ email: email.trim(), password });
      // If the Core API signals MFA is required it returns 200 with an
      // mfa_required marker instead of tokens (docs/authentication.md §2).
      if ('mfa_required' in res && res.mfa_required) {
        setStep('mfa');
        return;
      }
      completeSignIn(res.access_token, res.refresh_token);
    } catch (err) {
      setError(
        err instanceof ApiError
          ? err.status === 429
            ? `Too many attempts. Try again in ${err.retryAfter ?? 'a few'} seconds.`
            : 'Email or password is incorrect.'
          : 'Could not sign in. Check your connection and try again.',
      );
    } finally {
      setPending(false);
    }
  };

  const submitMfa = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      await verifyOtp('login_mfa', otp.trim());
      // The OTP verify response carries the session (server-side session
      // upgrade after step-up).
      const res = await login({ email: email.trim(), password });
      if ('mfa_required' in res && res.mfa_required) {
        setError('Verification did not complete. Try again.');
        return;
      }
      completeSignIn(res.access_token, res.refresh_token);
    } catch {
      setError("That code didn't work. Request a new one and try again.");
    } finally {
      setPending(false);
    }
  };

  const completeSignIn = (accessToken: string, refreshToken: string) => {
    const identity = identityFromAccessToken(accessToken) ?? { sub: 'unknown' };
    signIn(identity, { access_token: accessToken, refresh_token: refreshToken });
    if (onSignedIn) {
      onSignedIn();
    } else {
      navigate(nextPath, { replace: true });
    }
  };

  return (
    <div className="px" style={{ paddingTop: 24, paddingBottom: 24 }}>
      <div className="brand-lockup" style={{ marginBottom: 16 }}>
        <img src="/icon-mark.png" alt="AnbarrPay mark" className="brand-mark" />
        <img src="/anbarrpay-logo.svg" alt="AnbarrPay" className="brand-logo" />
      </div>

      {expired && (
        <div className="card" style={{ padding: 14, marginBottom: 12 }}>
          <p className="muted" style={{ margin: 0, fontSize: '.85rem' }}>
            Your session ended. Sign in again to continue — nothing was lost.
          </p>
        </div>
      )}

      {step === 'credentials' ? (
        <>
          <h2 style={{ margin: '0 0 12px' }}>Sign in</h2>
          <label style={{ marginBottom: 12 }}>
            Email
            <input
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              type="email"
              autoComplete="email"
              inputMode="email"
            />
          </label>
          <label style={{ marginBottom: 12 }}>
            Password
            <input
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              type="password"
              autoComplete="current-password"
            />
          </label>
          {error && (
            <p className="form-error" role="alert">
              {error}
            </p>
          )}
          <button
            type="button"
            className="button"
            style={{ width: '100%' }}
            disabled={!emailValid || password.length === 0 || pending}
            onClick={() => void submitCredentials()}
          >
            {pending ? 'Signing in…' : 'Sign in'}
          </button>
          <div style={{ display: 'flex', justifyContent: 'space-between', marginTop: 12 }}>
            <Link to="/forgot-password" className="link">
              Forgot password?
            </Link>
            <Link to="/register" className="link">
              Create account
            </Link>
          </div>
          <p className="faint" style={{ fontSize: '.72rem', marginTop: 16 }}>
            Signing in from a new device triggers a security check and may ask for a one-time code.
          </p>
        </>
      ) : (
        <>
          <h2 style={{ margin: '0 0 12px' }}>Verify it's you</h2>
          <p className="muted" style={{ fontSize: '.85rem' }}>
            We sent a 6-digit code to your registered contact. Enter it to finish signing in.
          </p>
          <label style={{ marginBottom: 12 }}>
            One-time code
            <input
              value={otp}
              onChange={(e) => setOtp(e.target.value.replace(/\D/g, '').slice(0, 6))}
              inputMode="numeric"
              autoComplete="one-time-code"
            />
          </label>
          {error && (
            <p className="form-error" role="alert">
              {error}
            </p>
          )}
          <button
            type="button"
            className="button"
            style={{ width: '100%' }}
            disabled={otp.length < 6 || pending}
            onClick={() => void submitMfa()}
          >
            {pending ? 'Verifying…' : 'Verify and sign in'}
          </button>
          <button type="button" className="link" style={{ width: '100%', marginTop: 10 }} onClick={() => setStep('credentials')}>
            ← Use a different account
          </button>
        </>
      )}
    </div>
  );
}

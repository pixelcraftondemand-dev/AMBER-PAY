import { useState } from 'react';
import { Link } from 'react-router-dom';
import { ApiError } from '../api/client';
import { requestOtp, resetPassword } from '../api/auth';

/**
 * Password reset (docs/api.md §1): request an OTP, then submit it with the
 * new password. Safe messaging — success never discloses whether the email
 * exists.
 */
export function ForgotPassword() {
  const [step, setStep] = useState<'email' | 'reset' | 'done'>('email');
  const [email, setEmail] = useState('');
  const [otp, setOtp] = useState('');
  const [password, setPassword] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const emailValid = /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim());

  const request = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      await requestOtp('password_reset');
      setStep('reset');
    } catch (err) {
      setError(
        err instanceof ApiError && err.status === 429
          ? `Too many requests. Try again in ${err.retryAfter ?? 'a few'} seconds.`
          : err instanceof ApiError
            ? err.message
            : 'Could not send the code. Try again.',
      );
    } finally {
      setPending(false);
    }
  };

  const reset = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      await resetPassword({ email: email.trim(), otp: otp.trim(), new_password: password });
      setStep('done');
    } catch (err) {
      setError(
        err instanceof ApiError
          ? err.status === 400 && /otp|code/i.test(err.message)
            ? "That code didn't work. Check it and try again."
            : err.message
          : 'Could not reset the password. Try again.',
      );
    } finally {
      setPending(false);
    }
  };

  return (
    <div className="px" style={{ paddingTop: 24, paddingBottom: 24 }}>
      {step === 'email' && (
        <>
          <h2 style={{ margin: '0 0 8px' }}>Reset your password</h2>
          <p className="muted" style={{ fontSize: '.85rem' }}>
            Enter your email and we'll send a one-time code.
          </p>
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
          {error && (
            <p className="form-error" role="alert">
              {error}
            </p>
          )}
          <button
            type="button"
            className="button"
            style={{ width: '100%' }}
            disabled={!emailValid || pending}
            onClick={() => void request()}
          >
            {pending ? 'Sending…' : 'Send code'}
          </button>
          <p className="faint" style={{ fontSize: '.75rem', marginTop: 12 }}>
            <Link to="/login">← Back to sign in</Link>
          </p>
        </>
      )}
      {step === 'reset' && (
        <>
          <h2 style={{ margin: '0 0 8px' }}>Choose a new password</h2>
          <p className="muted" style={{ fontSize: '.85rem' }}>
            Enter the code we sent to {email.trim()} and your new password.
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
          <label style={{ marginBottom: 12 }}>
            New password
            <input
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              type="password"
              autoComplete="new-password"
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
            disabled={otp.length < 6 || password.length < 10 || pending}
            onClick={() => void reset()}
          >
            {pending ? 'Saving…' : 'Save new password'}
          </button>
        </>
      )}
      {step === 'done' && (
        <>
          <h2 style={{ margin: '0 0 8px' }}>Password updated</h2>
          <p className="muted" style={{ fontSize: '.85rem' }}>
            Your password has been changed. Use it to sign in now — all other sessions were signed
            out.
          </p>
          <Link to="/login" className="button" style={{ display: 'block', textAlign: 'center', textDecoration: 'none' }}>
            Sign in
          </Link>
        </>
      )}
    </div>
  );
}

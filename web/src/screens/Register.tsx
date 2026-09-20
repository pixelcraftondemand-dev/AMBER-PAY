import { useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ApiError } from '../api/client';
import { register } from '../api/auth';
import { identityFromAccessToken, signIn } from '../lib/session';
import { normalizePhone } from '../lib/phone';

/**
 * Registration (docs/ux-flows.md §1 /register, docs/api.md §1). Creates the
 * user + wallets and signs the user in. KYC data is collected next on /kyc —
 * the API's kyc fields move there so the client never stores ID numbers
 * longer than needed.
 */
export function Register() {
  const navigate = useNavigate();
  const [fullName, setFullName] = useState('');
  const [email, setEmail] = useState('');
  const [phone, setPhone] = useState('');
  const [password, setPassword] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [field, setField] = useState<string | null>(null);

  const phoneResult = normalizePhone(phone);
  const emailValid = /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim());
  const passwordStrong = password.length >= 10;

  const submit = async () => {
    if (pending) return;
    if (!phoneResult.ok) {
      setError('Enter a valid Sierra Leone or international number.');
      setField('phone');
      return;
    }
    setPending(true);
    setError(null);
    setField(null);
    try {
      const res = await register({
        email: email.trim(),
        phone: phoneResult.e164,
        full_name: fullName.trim(),
        password,
      });
      const identity = identityFromAccessToken(res.access_token) ?? { sub: 'new-user' };
      signIn(identity, { access_token: res.access_token, refresh_token: res.refresh_token });
      navigate('/kyc', { replace: true });
    } catch (err) {
      if (err instanceof ApiError) {
        setField(err.field ?? null);
        setError(err.message);
      } else {
        setError('Could not create your account. Check your connection and try again.');
      }
    } finally {
      setPending(false);
    }
  };

  return (
    <div className="px" style={{ paddingTop: 24, paddingBottom: 24 }}>
      <div className="brand-lockup" style={{ marginBottom: 16 }}>
        <img src="/icon-mark.png" alt="AnbarrPay mark" className="brand-mark" />
        <img src="/anbarrpay-logo.svg" alt="AnbarrPay" className="brand-logo" />
      </div>
      <h2 style={{ margin: '0 0 4px' }}>Create your account</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Takes a couple of minutes. You'll verify your identity next (KYC) — it unlocks higher
        limits.
      </p>

      <label style={{ marginBottom: 12 }}>
        Full name
        <input
          value={fullName}
          onChange={(e) => setFullName(e.target.value)}
          autoComplete="name"
        />
      </label>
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
        Phone
        <input
          value={phone}
          onChange={(e) => setPhone(e.target.value)}
          type="tel"
          placeholder="076 123456"
          autoComplete="tel"
        />
      </label>
      {phone && !phoneResult.ok && (
        <p className="form-error" role="alert">
          {phoneResult.reason === 'too_short'
            ? 'That number looks too short.'
            : phoneResult.reason === 'too_long'
              ? 'That number looks too long.'
              : 'Use digits, spaces, or a leading +.'}
        </p>
      )}
      <label style={{ marginBottom: 4 }}>
        Password
        <input
          value={password}
          onChange={(e) => setPassword(e.target.value)}
          type="password"
          autoComplete="new-password"
        />
      </label>
      <p className="faint" style={{ fontSize: '.72rem', margin: '4px 0 12px' }}>
        {password.length === 0
          ? 'At least 10 characters.'
          : passwordStrong
            ? 'Good password.'
            : `${10 - password.length} more characters to go.`}
      </p>

      {(error || field) && (
        <p className="form-error" role="alert">
          {error}
        </p>
      )}
      <button
        type="button"
        className="button"
        style={{ width: '100%' }}
        disabled={
          !fullName.trim() || !emailValid || !phoneResult.ok || !passwordStrong || pending
        }
        onClick={() => void submit()}
      >
        {pending ? 'Creating…' : 'Create account'}
      </button>
      <p className="faint" style={{ fontSize: '.75rem', marginTop: 12 }}>
        Already have an account? <Link to="/login">Sign in</Link>
      </p>
    </div>
  );
}

import { useState } from 'react';
import { Link } from 'react-router-dom';
import { ApiError } from '../api/client';
import type { MeResponse } from '../api/types';
import { request } from '../api/requests';
import { setPin, requestOtp } from '../api/auth';
import { verifyPin } from '../api/pin';
import { IconLock, IconPhone, IconShieldNote } from '../components/Icons';
import { ConfirmSheet } from '../components/ConfirmSheet';
import { ScreenState } from '../components/ScreenState';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';
import { markExpired, useSession } from '../lib/session';

/**
 * Security centre (docs/ux-flows.md §3.6, docs/authentication.md §7): PIN
 * change (with OTP), account freeze/unfreeze, device & session registry
 * links. Identity comes from GET /v1/me; without a session the screen says so
 * and offers sign-in rather than simulating capabilities.
 */
export function Security() {
  const online = useOnline();
  const session = useSession();
  const { key } = useIdempotentKey();
  const authed = session.kind === 'signedIn';
  const meQuery = useApiQuery<MeResponse>(authed && online ? '/me' : null);

  const [pinMode, setPinMode] = useState(false);
  const [otpSent, setOtpSent] = useState(false);
  const [otp, setOtp] = useState('');
  const [newPin, setNewPin] = useState('');
  const [pinError, setPinError] = useState<string | null>(null);
  const [pinSaved, setPinSaved] = useState(false);

  const [freezeOpen, setFreezeOpen] = useState(false);
  const [unfreezeOpen, setUnfreezeOpen] = useState(false);
  const [freezePin, setFreezePin] = useState('');
  const [freezeBusy, setFreezeBusy] = useState(false);
  const [freezeError, setFreezeError] = useState<string | null>(null);

  const me = meQuery.state.kind === 'ready' ? meQuery.state.data : null;
  const frozen = me?.frozen ?? false;

  const startPinChange = async () => {
    setPinError(null);
    try {
      await requestOtp('pin_change');
      setOtpSent(true);
    } catch (err) {
      setPinError(
        err instanceof ApiError ? err.message : 'Could not send the code. Try again.',
      );
    }
  };

  const savePin = async () => {
    setPinError(null);
    try {
      await setPin(newPin, otp.trim());
      setPinSaved(true);
      setPinMode(false);
      setOtp('');
      setNewPin('');
      setOtpSent(false);
    } catch (err) {
      setPinError(
        err instanceof ApiError && /otp|code/i.test(err.message)
          ? "That code didn't work. Check it and try again."
          : err instanceof ApiError
            ? err.message
            : 'Could not change the PIN. Try again.',
      );
    }
  };

  const freeze = async () => {
    if (freezeBusy) return;
    setFreezeBusy(true);
    setFreezeError(null);
    try {
      await request('/security/freeze', {
        method: 'POST',
        idempotencyKey: key,
        body: { reason: 'user_initiated' },
      });
      setFreezeOpen(false);
      meQuery.reload();
    } catch (err) {
      setFreezeError(err instanceof ApiError ? err.message : 'Could not freeze the account. Try again.');
    } finally {
      setFreezeBusy(false);
    }
  };

  const unfreeze = async () => {
    if (freezeBusy) return;
    setFreezeBusy(true);
    setFreezeError(null);
    try {
      // Unfreeze is strong-auth: PIN first (docs/ux-flows.md §3.6).
      const token = await verifyPin(freezePin);
      await request('/security/unfreeze', {
        method: 'POST',
        idempotencyKey: key,
        pinToken: token,
      });
      setUnfreezeOpen(false);
      setFreezePin('');
      meQuery.reload();
    } catch (err) {
      setFreezeError(err instanceof ApiError ? err.message : 'Could not unfreeze. Try again.');
    } finally {
      setFreezeBusy(false);
    }
  };

  if (!online) return <ScreenState kind="offline" onRetry={meQuery.reload} />;

  if (!authed) {
    return (
      <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
        <h2 style={{ margin: '0 0 8px' }}>Security centre</h2>
        <div className="card" style={{ padding: 14 }}>
          <p className="muted" style={{ margin: '0 0 10px', fontSize: '.85rem' }}>
            You're not signed in. Sign in to manage your PIN, devices, sessions, and account
            freeze.
          </p>
          <Link to="/login" className="button" style={{ display: 'block', textAlign: 'center', textDecoration: 'none' }}>
            Sign in
          </Link>
        </div>
      </div>
    );
  }

  if (meQuery.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (meQuery.state.kind === 'error') {
    // 401 after refresh failure: the session store already flipped to
    // expired; nudge the gate by clearing local state.
    if (meQuery.state.message.includes('401')) markExpired();
    return <ScreenState kind="error" message={meQuery.state.message} onRetry={meQuery.reload} />;
  }

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Security centre</h2>
      {me && (
        <p className="muted" style={{ fontSize: '.85rem' }}>
          {me.full_name}
          {me.email ? ` · ${me.email}` : me.phone ? ` · ${me.phone}` : ''} · KYC{' '}
          {me.kyc_status}
        </p>
      )}

      {frozen && (
        <div className="card" style={{ padding: 14, marginBottom: 12, borderColor: 'var(--red-700)' }}>
          <p className="muted" style={{ margin: 0, fontSize: '.85rem' }}>
            <strong>Your account is frozen.</strong> Money movement is blocked until you unfreeze
            it with your PIN.
          </p>
        </div>
      )}

      <div className="group-label">Transaction PIN</div>
      {!pinMode ? (
        <div className="set-row">
          <div className="left">
            <span className="ic">
              <IconLock />
            </span>
            <div>
              <div className="lbl">Change PIN</div>
              <div className="sub">Requires a one-time code</div>
            </div>
          </div>
          <button type="button" className="link" onClick={() => void startPinChange()}>
            Change
          </button>
        </div>
      ) : (
        <div className="card" style={{ padding: 14 }}>
          {!otpSent ? (
            <>
              <p className="muted" style={{ fontSize: '.85rem' }}>
                We'll text you a one-time code to authorize this change.
              </p>
              <button type="button" className="button" onClick={() => void startPinChange()}>
                Send code
              </button>
            </>
          ) : (
            <>
              <label>
                One-time code
                <input
                  value={otp}
                  onChange={(e) => setOtp(e.target.value.replace(/\D/g, '').slice(0, 6))}
                  inputMode="numeric"
                  autoComplete="one-time-code"
                />
              </label>
              <label style={{ marginTop: 10 }}>
                New PIN (4–6 digits)
                <input
                  value={newPin}
                  onChange={(e) => setNewPin(e.target.value.replace(/\D/g, '').slice(0, 6))}
                  inputMode="numeric"
                  autoComplete="new-password"
                />
              </label>
              {pinError && (
                <p className="form-error" role="alert" style={{ marginBottom: 0 }}>
                  {pinError}
                </p>
              )}
              <button
                type="button"
                className="button"
                disabled={otp.length < 4 || newPin.length < 4}
                onClick={() => void savePin()}
              >
                Save new PIN
              </button>
              <button type="button" className="link" onClick={() => setPinMode(false)}>
                Cancel
              </button>
            </>
          )}
        </div>
      )}
      {pinSaved && (
        <p className="muted" role="status" style={{ fontSize: '.8rem' }}>
          PIN updated.
        </p>
      )}

      <div className="group-label">Account</div>
      <div className="set-row">
        <div className="left">
          <span className="ic">
            <IconShieldNote size={16} stroke="var(--navy-700)" />
          </span>
          <div>
            <div className="lbl">{frozen ? 'Unfreeze account' : 'Freeze my account'}</div>
            <div className="sub">
              {frozen
                ? 'Restore money movement (PIN required)'
                : 'Immediately block all money movement if something feels wrong'}
            </div>
          </div>
        </div>
        <button
          type="button"
          className="link"
          onClick={() => (frozen ? setUnfreezeOpen(true) : setFreezeOpen(true))}
        >
          {frozen ? 'Unfreeze' : 'Freeze'}
        </button>
      </div>

      <div className="group-label">Devices & sessions</div>
      <div className="set-row">
        <div className="left">
          <span className="ic">
            <IconPhone />
          </span>
          <div>
            <div className="lbl">Devices</div>
            <div className="sub">Browsers and phones bound to your account</div>
          </div>
        </div>
        <Link to="/settings/security/devices" className="link">
          Manage
        </Link>
      </div>
      <div className="set-row">
        <div className="left">
          <span className="ic">
            <IconShieldNote size={16} stroke="var(--navy-700)" />
          </span>
          <div>
            <div className="lbl">Active sessions</div>
            <div className="sub">Sign out of any device remotely</div>
          </div>
        </div>
        <Link to="/settings/security/sessions" className="link">
          Manage
        </Link>
      </div>

      <ConfirmSheet
        open={freezeOpen}
        title="Freeze your account?"
        body="All money movement stops immediately — payments, withdrawals, everything. You can unfreeze with your PIN when you feel safe again."
        confirmLabel={freezeBusy ? 'Freezing…' : 'Freeze account'}
        onConfirm={() => void freeze()}
        onCancel={() => setFreezeOpen(false)}
      />

      <ConfirmSheet
        open={unfreezeOpen}
        title="Unfreeze account"
        body="Confirm with your transaction PIN to restore money movement."
        confirmLabel={freezeBusy ? 'Unfreezing…' : 'Unfreeze'}
        onConfirm={() => void unfreeze()}
        onCancel={() => {
          setUnfreezeOpen(false);
          setFreezePin('');
          setFreezeError(null);
        }}
      >
        <label>
          PIN
          <input
            value={freezePin}
            onChange={(e) => setFreezePin(e.target.value.replace(/\D/g, '').slice(0, 6))}
            inputMode="numeric"
            type="password"
            autoComplete="off"
          />
        </label>
        {freezeError && (
          <p className="form-error" role="alert" style={{ marginBottom: 0 }}>
            {freezeError}
          </p>
        )}
      </ConfirmSheet>
    </div>
  );
}

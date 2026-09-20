import { useState } from 'react';
import { ApiError } from '../api/client';
import type { DeviceRecord, SessionRecord } from '../api/types';
import { request } from '../api/requests';
import { ScreenState } from '../components/ScreenState';
import { useApiQuery } from '../hooks/useApiQuery';
import { useOnline } from '../hooks/useOnline';
import { markExpired } from '../lib/session';

/**
 * Device registry (docs/api.md §18, docs/authentication.md §11): the list is
 * the server's binding record — the client's local device id is informational
 * only. Revoking the current device signs this browser out.
 */
export function Devices() {
  const online = useOnline();
  const query = useApiQuery<DeviceRecord[]>(online ? '/security/devices' : null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const revoke = async (device: DeviceRecord) => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await request(`/security/devices/${device.id}`, { method: 'DELETE' });
      if (device.current) {
        // Server has already killed this device's sessions.
        markExpired();
      }
      query.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not remove the device. Try again.');
    } finally {
      setBusy(false);
    }
  };

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const devices = query.state.data;

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Devices</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Browsers and phones bound to your account. Removing a device signs out its sessions.
      </p>
      {error && (
        <p className="form-error" role="alert">
          {error}
        </p>
      )}
      {devices.length === 0 ? (
        <p className="empty-note">No devices registered yet.</p>
      ) : (
        devices.map((d) => (
          <div key={d.id} className="set-row">
            <div className="left">
              <span className="ic" aria-hidden>
                {d.current ? '★' : '•'}
              </span>
              <div>
                <div className="lbl">
                  {d.label} {d.current && '(this device)'}
                </div>
                <div className="sub">
                  Added {new Date(d.created_at).toLocaleDateString()}
                  {d.last_seen_at
                    ? ` · last seen ${new Date(d.last_seen_at).toLocaleString()}`
                    : ''}
                </div>
              </div>
            </div>
            <button
              type="button"
              className="link"
              disabled={busy}
              onClick={() => void revoke(d)}
              aria-label={`Remove ${d.label}`}
            >
              Remove
            </button>
          </div>
        ))
      )}
    </div>
  );
}

/**
 * Active sessions (docs/api.md §18): revocation is server-side; "sign out
 * everywhere else" is the standard hygiene action after a suspicious notice.
 */
export function Sessions() {
  const online = useOnline();
  const query = useApiQuery<SessionRecord[]>(online ? '/security/sessions' : null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const revoke = async (session: SessionRecord) => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await request(`/security/sessions/${session.id}`, { method: 'DELETE' });
      if (session.current) {
        markExpired();
      }
      query.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not sign out that session. Try again.');
    } finally {
      setBusy(false);
    }
  };

  const revokeOthers = async () => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await request('/security/sessions/revoke-others', { method: 'POST' });
      query.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not sign out other sessions. Try again.');
    } finally {
      setBusy(false);
    }
  };

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const sessions = query.state.data;

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Active sessions</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Where you're signed in. Locations show only coarse prefixes — never full addresses.
      </p>
      {error && (
        <p className="form-error" role="alert">
          {error}
        </p>
      )}
      {sessions.length === 0 ? (
        <p className="empty-note">No active sessions.</p>
      ) : (
        sessions.map((s) => (
          <div key={s.id} className="set-row">
            <div className="left">
              <span className="ic" aria-hidden>
                {s.current ? '★' : '•'}
              </span>
              <div>
                <div className="lbl">{s.current ? 'This session' : `Session ${s.id.slice(0, 8)}`}</div>
                <div className="sub">
                  Started {new Date(s.created_at).toLocaleString()}
                  {s.ip_prefix ? ` · ${s.ip_prefix}` : ''}
                </div>
              </div>
            </div>
            {!s.current && (
              <button
                type="button"
                className="link"
                disabled={busy}
                onClick={() => void revoke(s)}
                aria-label={`Sign out session ${s.id.slice(0, 8)}`}
              >
                Sign out
              </button>
            )}
          </div>
        ))
      )}
      {sessions.length > 1 && (
        <button
          type="button"
          className="button button-ghost"
          style={{ width: '100%', marginTop: 12 }}
          disabled={busy}
          onClick={() => void revokeOthers()}
        >
          Sign out everywhere else
        </button>
      )}
    </div>
  );
}

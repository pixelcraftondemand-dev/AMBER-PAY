import { useState } from 'react';
import { ApiError } from '../api/client';
import type { ApiKeyCreated, ApiKeyRecord, ApiKeyRotated } from '../api/types';
import { request } from '../api/requests';
import { ScreenState } from '../components/ScreenState';
import { ConfirmSheet } from '../components/ConfirmSheet';
import { verifyPin } from '../api/pin';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

const SCOPES = [
  { value: 'checkouts:write', label: 'Create checkouts' },
  { value: 'checkouts:read', label: 'View checkouts' },
  { value: 'refunds:write', label: 'Issue refunds' },
  { value: 'webhooks:read', label: 'Read webhook deliveries' },
];

/**
 * API keys (docs/ux-flows.md §3.6, docs/api.md §19). The secret is shown
 * exactly once, at creation/rotation, and never leaves this render — there is
 * deliberately no "copy later" path, because the server does not store it in
 * recoverable form.
 */
export function ApiKeys() {
  const online = useOnline();
  const query = useApiQuery<ApiKeyRecord[]>(online ? '/api-keys' : null);
  const { key, reset } = useIdempotentKey();

  const [createOpen, setCreateOpen] = useState(false);
  const [label, setLabel] = useState('');
  const [scopes, setScopes] = useState<string[]>(['checkouts:write', 'checkouts:read']);
  const [pin, setPin] = useState('');
  const [pinToken, setPinToken] = useState<string | null>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [shownSecret, setShownSecret] = useState<string | null>(null);
  const [revealTarget, setRevealTarget] = useState<ApiKeyRecord | null>(null);
  const [rotating, setRotating] = useState(false);
  const [revokeTarget, setRevokeTarget] = useState<ApiKeyRecord | null>(null);
  const [revoking, setRevoking] = useState(false);

  const create = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      const token = pinToken ?? (await verifyPin(pin));
      setPinToken(token);
      setPin('');
      const created = await request<ApiKeyCreated>('/api-keys', {
        method: 'POST',
        idempotencyKey: key,
        pinToken: token,
        body: { label: label.trim(), scopes },
      });
      setCreateOpen(false);
      setShownSecret(created.secret);
      reset();
      query.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not create the key. Try again.');
    } finally {
      setPending(false);
    }
  };

  const rotate = async () => {
    if (!revealTarget || rotating) return;
    setRotating(true);
    setError(null);
    try {
      const rotated = await request<ApiKeyRotated>(`/api-keys/${revealTarget.id}/rotate`, {
        method: 'POST',
        idempotencyKey: key,
      });
      setRevealTarget(null);
      setShownSecret(rotated.secret);
      query.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not rotate the key. Try again.');
      setRevealTarget(null);
    } finally {
      setRotating(false);
    }
  };

  const revoke = async () => {
    if (!revokeTarget || revoking) return;
    setRevoking(true);
    try {
      await request(`/api-keys/${revokeTarget.id}`, { method: 'DELETE' });
      setRevokeTarget(null);
      query.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not revoke the key. Try again.');
      setRevokeTarget(null);
    } finally {
      setRevoking(false);
    }
  };

  const openCreate = () => {
    setLabel('');
    setScopes(['checkouts:write', 'checkouts:read']);
    setPin('');
    setPinToken(null);
    setError(null);
    setCreateOpen(true);
  };

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const keys = query.state.data;

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>API keys</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Server-to-server keys for merchants. Secrets are shown once — store them in your own
        secret manager when you create them.
      </p>
      {error && (
        <p className="form-error" role="alert">
          {error}
        </p>
      )}

      {keys.length === 0 ? (
        <p className="empty-note">No API keys yet.</p>
      ) : (
        keys.map((k) => (
          <div key={k.id} className="set-row">
            <div className="left">
              <span className="ic" aria-hidden>
                ⚿
              </span>
              <div>
                <div className="lbl">{k.label}</div>
                <div className="sub">
                  {k.scopes.join(', ')} · created {new Date(k.created_at).toLocaleDateString()}
                  {k.last_used_at
                    ? ` · last used ${new Date(k.last_used_at).toLocaleDateString()}`
                    : ' · never used'}
                </div>
              </div>
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <span className={`pill ${k.status === 'active' ? 'pill-completed' : 'pill-pending'} pill-sm`}>
                {k.status}
              </span>
              <button type="button" className="link" onClick={() => setRevealTarget(k)}>
                Rotate
              </button>
              <button
                type="button"
                className="link"
                onClick={() => setRevokeTarget(k)}
                aria-label={`Revoke ${k.label}`}
              >
                Revoke
              </button>
            </div>
          </div>
        ))
      )}

      <button type="button" className="button" style={{ width: '100%', marginTop: 12 }} onClick={openCreate}>
        Create API key
      </button>

      <ConfirmSheet
        open={createOpen}
        title="Create API key"
        body="Name the key and pick only the scopes it needs. You'll see the secret once."
        confirmLabel={pending ? 'Creating…' : 'Create with PIN'}
        onConfirm={() => void create()}
        onCancel={() => {
          setCreateOpen(false);
          setError(null);
        }}
      >
        <label style={{ marginBottom: 10 }}>
          Label
          <input
            value={label}
            onChange={(e) => setLabel(e.target.value)}
            placeholder="e.g. Online store backend"
            maxLength={60}
          />
        </label>
        <fieldset style={{ border: 'none', margin: '0 0 10px', padding: 0 }}>
          <legend className="group-label" style={{ margin: 0 }}>Scopes</legend>
          {SCOPES.map((s) => (
            <label key={s.value} style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 6, fontSize: '.85rem' }}>
              <input
                type="checkbox"
                checked={scopes.includes(s.value)}
                onChange={(e) =>
                  setScopes((prev) =>
                    e.target.checked ? [...prev, s.value] : prev.filter((x) => x !== s.value),
                  )
                }
              />
              {s.label} <code>{s.value}</code>
            </label>
          ))}
        </fieldset>
        <p className="faint" style={{ fontSize: '.72rem' }}>
          Confirm with your transaction PIN (sensitive action).
        </p>
        <label>
          PIN
          <input
            value={pin}
            onChange={(e) => setPin(e.target.value.replace(/\D/g, '').slice(0, 6))}
            inputMode="numeric"
            autoComplete="off"
            type="password"
          />
        </label>
        {error && (
          <p className="form-error" role="alert">
            {error}
          </p>
        )}
      </ConfirmSheet>

      <ConfirmSheet
        open={revealTarget !== null}
        title="Rotate key"
        body={`Generate a new secret for "${revealTarget?.label ?? ''}"? The old secret keeps working until the new one is retired — update your servers promptly.`}
        confirmLabel={rotating ? 'Rotating…' : 'Rotate'}
        onConfirm={() => void rotate()}
        onCancel={() => setRevealTarget(null)}
      />

      <ConfirmSheet
        open={revokeTarget !== null}
        title="Revoke API key"
        body={`Revoke "${revokeTarget?.label ?? ''}" immediately? Requests signed with it will start failing.`}
        confirmLabel={revoking ? 'Revoking…' : 'Revoke now'}
        onConfirm={() => void revoke()}
        onCancel={() => setRevokeTarget(null)}
      />

      {shownSecret && (
        <ConfirmSheet
          open
          title="Copy your secret now"
          body="This is the only time the secret is shown. AnbarrPay cannot recover it later."
          confirmLabel="I've stored it safely"
          onConfirm={() => setShownSecret(null)}
          onCancel={() => setShownSecret(null)}
        >
          <code
            style={{
              display: 'block',
              padding: '10px 12px',
              fontSize: '.8rem',
              wordBreak: 'break-all',
              userSelect: 'all',
            }}
          >
            {shownSecret}
          </code>
        </ConfirmSheet>
      )}
    </div>
  );
}

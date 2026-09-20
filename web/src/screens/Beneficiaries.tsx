import { useState } from 'react';
import { ApiError } from '../api/client';
import type { Beneficiary, BeneficiaryKind, BeneficiaryStatus } from '../api/types';
import { request } from '../api/requests';
import { verifyPin } from '../api/pin';
import { ScreenState } from '../components/ScreenState';
import { ConfirmSheet } from '../components/ConfirmSheet';
import { Keypad, PinDots } from '../components/Keypad';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';
import { normalizePhone } from '../lib/phone';

/**
 * Beneficiaries (docs/ux-flows.md §3.4, docs/api.md §13). A sensitive-action
 * screen: adding a beneficiary requires PIN authorization, surfaces the
 * cooling-off window honestly, and never blocks on client-side risk rules —
 * `blocked` status comes from the server without reasons.
 */
export function Beneficiaries() {
  const online = useOnline();
  const query = useApiQuery<Beneficiary[]>(online ? '/beneficiaries' : null);
  const { key, reset } = useIdempotentKey();

  const [addOpen, setAddOpen] = useState(false);
  const [kind, setKind] = useState<BeneficiaryKind>('mobile_money');
  const [identifier, setIdentifier] = useState('');
  const [label, setLabel] = useState('');
  const [pin, setPin] = useState('');
  const [pinToken, setPinToken] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [created, setCreated] = useState<Beneficiary | null>(null);
  const [removeTarget, setRemoveTarget] = useState<Beneficiary | null>(null);
  const [removing, setRemoving] = useState(false);

  const phoneResult = normalizePhone(identifier);

  const submit = async () => {
    if (submitting) return;
    setSubmitting(true);
    setError(null);
    try {
      const token = pinToken ?? (await verifyPin(pin));
      setPinToken(token);
      setPin('');
      const createdBeneficiary = await request<Beneficiary>('/beneficiaries', {
        method: 'POST',
        idempotencyKey: key,
        pinToken: token,
        body: {
          kind,
          identifier:
            kind === 'mobile_money'
              ? phoneResult.ok
                ? phoneResult.e164
                : identifier.trim()
              : identifier.trim(),
          label: label.trim() || undefined,
        },
      });
      setCreated(createdBeneficiary);
      setAddOpen(false);
      reset();
    } catch (err) {
      setError(
        err instanceof ApiError ? err.message : 'Could not add the beneficiary. Try again.',
      );
    } finally {
      setSubmitting(false);
    }
  };

  const identifierValid =
    kind === 'mobile_money' ? phoneResult.ok : /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(identifier.trim());

  const remove = async () => {
    if (!removeTarget || removing) return;
    setRemoving(true);
    try {
      await request(`/beneficiaries/${removeTarget.id}`, { method: 'DELETE' });
      setRemoveTarget(null);
      query.reload();
    } catch (err) {
      setError(
        err instanceof ApiError ? err.message : 'Could not remove the beneficiary. Try again.',
      );
      setRemoveTarget(null);
    } finally {
      setRemoving(false);
    }
  };

  const openAdd = () => {
    setKind('mobile_money');
    setIdentifier('');
    setLabel('');
    setPin('');
    setPinToken(null);
    setError(null);
    setAddOpen(true);
  };

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const list = query.state.data;
  const statusPill = (status: BeneficiaryStatus) =>
    status === 'active' ? (
      <span className="pill pill-completed">Verified</span>
    ) : status === 'blocked' ? (
      <span className="pill pill-failed">Blocked</span>
    ) : (
      <span className="pill pill-pending">Pending verification</span>
    );

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Beneficiaries</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Saved payees for withdrawals and quick sends. New destinations go through verification and,
        where required, a cooling-off window before first use.
      </p>

      {list.length === 0 ? (
        <p className="empty-note">No beneficiaries yet.</p>
      ) : (
        list.map((b) => (
          <div key={b.id} className="set-row">
            <div className="left">
              <span className="ic" aria-hidden>
                {b.kind === 'mobile_money' ? 'M' : 'A'}
              </span>
              <div>
                <div className="lbl">{b.label ?? b.identifier}</div>
                <div className="sub">
                  {b.identifier}
                  {b.cooling_off_until &&
                    new Date(b.cooling_off_until) > new Date() &&
                    ` · cooling off until ${new Date(b.cooling_off_until).toLocaleString()}`}
                </div>
              </div>
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              {statusPill(b.status)}
              <button
                type="button"
                className="link"
                onClick={() => setRemoveTarget(b)}
                aria-label={`Remove ${b.label ?? b.identifier}`}
              >
                Remove
              </button>
            </div>
          </div>
        ))
      )}

      <button type="button" className="button" style={{ width: '100%', marginTop: 12 }} onClick={openAdd}>
        Add beneficiary
      </button>

      <ConfirmSheet
        open={addOpen}
        title="Add beneficiary"
        body="Adding a payee is a sensitive action: it needs your PIN, and new destinations are verified before their first use."
        confirmLabel={submitting ? 'Adding…' : 'Add with PIN'}
        confirmDisabled={!identifierValid || pin.length < 4 || submitting}
        onConfirm={() => void submit()}
        onCancel={() => {
          setAddOpen(false);
          setError(null);
        }}
      >
        <label style={{ marginBottom: 10 }}>
          Type
          <select value={kind} onChange={(e) => setKind(e.target.value as BeneficiaryKind)}>
            <option value="mobile_money">Mobile money</option>
            <option value="anbarrpay">AnbarrPay account</option>
          </select>
        </label>
        <label style={{ marginBottom: 10 }}>
          {kind === 'mobile_money' ? 'Mobile number' : 'Email'}
          <input
            value={identifier}
            onChange={(e) => setIdentifier(e.target.value)}
            placeholder={kind === 'mobile_money' ? '076 123456' : 'name@example.com'}
            inputMode={kind === 'mobile_money' ? 'tel' : 'email'}
            autoComplete="off"
          />
        </label>
        <label style={{ marginBottom: 4 }}>
          Label (optional)
          <input value={label} onChange={(e) => setLabel(e.target.value)} maxLength={40} />
        </label>
        <PinDots filled={pin.length} />
        <div style={{ maxWidth: 220, margin: '0 auto' }}>
          <Keypad
            compact
            onDigit={(d) => setPin((p) => (p.length < 4 ? p + d : p))}
            onBackspace={() => setPin((p) => p.slice(0, -1))}
          />
        </div>
        {error && (
          <p className="form-error" role="alert">
            {error}
          </p>
        )}
      </ConfirmSheet>

      <ConfirmSheet
        open={removeTarget !== null}
        title="Remove beneficiary"
        body={`Remove ${removeTarget?.label ?? removeTarget?.identifier ?? ''}? They won't appear as a saved payee anymore.`}
        confirmLabel={removing ? 'Removing…' : 'Remove'}
        onConfirm={() => void remove()}
        onCancel={() => setRemoveTarget(null)}
      />

      {created && (
        <ConfirmSheet
          open
          title="Beneficiary added"
          body={
            created.status === 'active'
              ? `${created.label ?? created.identifier} is verified and ready to use.`
              : `${created.label ?? created.identifier} was added. It can be used once verification completes${created.cooling_off_until ? ` (cooling off until ${new Date(created.cooling_off_until).toLocaleString()})` : ''}.`
          }
          confirmLabel="Done"
          onConfirm={() => {
            setCreated(null);
            query.reload();
          }}
          onCancel={() => {
            setCreated(null);
            query.reload();
          }}
        />
      )}
    </div>
  );
}

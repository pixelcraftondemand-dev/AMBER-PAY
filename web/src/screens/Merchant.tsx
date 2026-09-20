import { useState } from 'react';
import { ApiError } from '../api/client';
import type { Checkout, MerchantSummary, PaymentLink, PaymentLinkInput } from '../api/types';
import { request } from '../api/requests';
import { Money } from '../components/Money';
import { StatusPill } from '../components/StatusPill';
import { ScreenState } from '../components/ScreenState';
import { ConfirmSheet } from '../components/ConfirmSheet';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

/**
 * Merchant dashboard (docs/ux-flows.md §1 /merchant): settlement summary,
 * checkout list, payment-link management. Refunds are new financial events
 * (§35) requiring PIN; the original record is never edited.
 */
export function Merchant() {
  const online = useOnline();
  const summary = useApiQuery<MerchantSummary>(online ? '/merchant/summary' : null);
  const links = useApiQuery<PaymentLink[]>(online ? '/payment-links' : null);
  const { key, reset } = useIdempotentKey();

  const [linkOpen, setLinkOpen] = useState(false);
  const [description, setDescription] = useState('');
  const [amountMinor, setAmountMinor] = useState<number | ''>('');
  const [currency, setCurrency] = useState<'SLE' | 'USD'>('SLE');
  const [singleUse, setSingleUse] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [createdLink, setCreatedLink] = useState<PaymentLink | null>(null);
  const [revokeTarget, setRevokeTarget] = useState<PaymentLink | null>(null);
  const [refundTarget, setRefundTarget] = useState<Checkout | null>(null);
  const [refundBusy, setRefundBusy] = useState(false);
  const [refundNote, setRefundNote] = useState<string | null>(null);

  const createLink = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      const body: PaymentLinkInput = {
        currency,
        description: description.trim(),
        single_use: singleUse || undefined,
      };
      if (amountMinor !== '') body.amount_minor = amountMinor;
      const link = await request<PaymentLink>('/payment-links', {
        method: 'POST',
        idempotencyKey: key,
        body,
      });
      setCreatedLink(link);
      setLinkOpen(false);
      setDescription('');
      setAmountMinor('');
      reset();
      links.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not create the link. Try again.');
    } finally {
      setPending(false);
    }
  };

  const revokeLink = async () => {
    if (!revokeTarget) return;
    try {
      await request(`/payment-links/${revokeTarget.id}/revoke`, { method: 'POST' });
      setRevokeTarget(null);
      links.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not revoke the link.');
      setRevokeTarget(null);
    }
  };

  const refund = async () => {
    if (!refundTarget || refundBusy) return;
    setRefundBusy(true);
    setRefundNote(null);
    try {
      await request(`/checkouts/${refundTarget.id}/refund`, {
        method: 'POST',
        idempotencyKey: key,
        body: {},
      });
      setRefundNote(`Refund for ${refundTarget.id.slice(0, 8)} posted.`);
      setRefundTarget(null);
      reset();
      summary.reload();
    } catch (err) {
      setRefundNote(err instanceof ApiError ? err.message : 'Refund failed.');
      setRefundTarget(null);
    } finally {
      setRefundBusy(false);
    }
  };

  if (!online) return <ScreenState kind="offline" />;
  if (summary.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (summary.state.kind === 'error') {
    return <ScreenState kind="error" message={summary.state.message} onRetry={summary.reload} />;
  }

  const s = summary.state.data;
  const completed = (c: Checkout) => c.status.toUpperCase() === 'COMPLETED';

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Merchant</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Checkouts, payment links, and settlement — your records, updated live.
      </p>

      <div className="card-flat" style={{ padding: '4px 14px', marginTop: 8 }}>
        <div className="review-row">
          <span className="rv-label muted">Settled</span>
          <span className="rv-value">
            <Money minor={s.settled_minor} currency={s.currency} />
          </span>
        </div>
        <div className="review-row">
          <span className="rv-label muted">Pending settlement</span>
          <span className="rv-value">
            <Money minor={s.pending_minor} currency={s.currency} />
          </span>
        </div>
        <div className="review-row">
          <span className="rv-label muted">Open checkouts</span>
          <span className="rv-value">{s.open_checkouts}</span>
        </div>
      </div>

      {refundNote && (
        <p className="muted" role="status" style={{ fontSize: '.8rem' }}>
          {refundNote}
        </p>
      )}
      {error && (
        <p className="form-error" role="alert">
          {error}
        </p>
      )}

      <div className="section-head">
        <h3>Checkouts</h3>
      </div>
      {s.recent_checkouts.length === 0 ? (
        <p className="empty-note">No checkouts yet.</p>
      ) : (
        s.recent_checkouts.map((c) => (
          <div key={c.id} className="set-row">
            <div className="left">
              <span className="ic" aria-hidden>
                {c.merchant_name.slice(0, 2).toUpperCase()}
              </span>
              <div>
                <div className="lbl">
                  <Money minor={c.amount_minor} currency={c.currency} />
                </div>
                <div className="sub">
                  {c.description ? `${c.description} · ` : ''}
                  {new Date(c.expires_at ?? Date.now()).toLocaleDateString?.() ?? ''}
                </div>
              </div>
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <StatusPill status={c.status} />
              {completed(c) && (
                <button type="button" className="link" onClick={() => setRefundTarget(c)}>
                  Refund
                </button>
              )}
            </div>
          </div>
        ))
      )}

      <div className="section-head">
        <h3>Payment links</h3>
        <button type="button" className="link" onClick={() => setLinkOpen(true)}>
          + New link
        </button>
      </div>
      {links.state.kind === 'ready' &&
        (links.state.data.length === 0 ? (
          <p className="empty-note">No payment links yet.</p>
        ) : (
          links.state.data.map((l) => (
            <div key={l.id} className="set-row">
              <div className="left">
                <span className="ic" aria-hidden>
                  ¶
                </span>
                <div>
                  <div className="lbl">{l.description ?? 'Payment link'}</div>
                  <div className="sub" style={{ wordBreak: 'break-all' }}>
                    {l.url}
                  </div>
                </div>
              </div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <span className={`pill ${l.status === 'ACTIVE' ? 'pill-completed' : 'pill-pending'} pill-sm`}>
                  {l.status}
                </span>
                {l.status === 'ACTIVE' && (
                  <button type="button" className="link" onClick={() => setRevokeTarget(l)}>
                    Revoke
                  </button>
                )}
              </div>
            </div>
          ))
        ))}

      <ConfirmSheet
        open={linkOpen}
        title="New payment link"
        body="Share the link with anyone; AnbarrPay verifies the amount and expiry before payment."
        confirmLabel={pending ? 'Creating…' : 'Create link'}
        onConfirm={() => void createLink()}
        onCancel={() => {
          setLinkOpen(false);
          setError(null);
        }}
      >
        <label style={{ marginBottom: 10 }}>
          Description
          <input
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            maxLength={120}
            placeholder="e.g. Invoice #1042"
          />
        </label>
        <label style={{ marginBottom: 10 }}>
          Amount (leave empty to let the payer choose)
          <input
            value={amountMinor === '' ? '' : (amountMinor / 100).toString()}
            onChange={(e) => {
              const v = e.target.value.trim();
              if (v === '') {
                setAmountMinor('');
                return;
              }
              const n = Number(v);
              if (Number.isFinite(n) && n > 0) setAmountMinor(Math.round(n * 100));
            }}
            inputMode="decimal"
            placeholder="Optional"
          />
        </label>
        <label style={{ marginBottom: 10 }}>
          Currency
          <select value={currency} onChange={(e) => setCurrency(e.target.value as 'SLE' | 'USD')}>
            <option value="SLE">SLE</option>
            <option value="USD">USD</option>
          </select>
        </label>
        <label style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: '.85rem' }}>
          <input type="checkbox" checked={singleUse} onChange={(e) => setSingleUse(e.target.checked)} />
          Single use (link dies after first payment)
        </label>
        {error && (
          <p className="form-error" role="alert" style={{ marginBottom: 0 }}>
            {error}
          </p>
        )}
      </ConfirmSheet>

      <ConfirmSheet
        open={revokeTarget !== null}
        title="Revoke payment link"
        body="Anyone opening it after revocation sees an expired page. This cannot be undone."
        confirmLabel="Revoke"
        onConfirm={() => void revokeLink()}
        onCancel={() => setRevokeTarget(null)}
      />

      <ConfirmSheet
        open={refundTarget !== null}
        title="Issue refund"
        body={`Refund the full amount of this checkout to the buyer? This posts a new financial event — the original record is never edited.`}
        confirmLabel={refundBusy ? 'Posting…' : 'Refund'}
        onConfirm={() => void refund()}
        onCancel={() => setRefundTarget(null)}
      />

      {createdLink && (
        <ConfirmSheet
          open
          title="Link created"
          body="Share this URL. It is bound to your merchant account and expires per its settings."
          confirmLabel="Done"
          onConfirm={() => setCreatedLink(null)}
          onCancel={() => setCreatedLink(null)}
        >
          <code style={{ display: 'block', padding: '10px 12px', fontSize: '.8rem', wordBreak: 'break-all', userSelect: 'all' }}>
            {createdLink.url}
          </code>
        </ConfirmSheet>
      )}
    </div>
  );
}

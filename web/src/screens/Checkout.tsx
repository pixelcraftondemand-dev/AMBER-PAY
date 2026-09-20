import { useCallback, useEffect, useState } from 'react';
import { useParams } from 'react-router-dom';
import { ApiError } from '../api/client';
import type { Checkout, PayResponse } from '../api/types';
import { request } from '../api/requests';
import { Money } from '../components/Money';
import { StatusPill } from '../components/StatusPill';
import { PayAuthPanel } from '../components/PayAuthPanel';
import { ScreenState } from '../components/ScreenState';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

type Phase =
  | { kind: 'view' }
  | { kind: 'confirming' }
  | { kind: 'done'; payment: PayResponse }
  | { kind: 'cancelled' };

/**
 * Buyer checkout (docs/ux-flows.md §3.5, docs/api.md §16). Everything shown —
 * merchant name, amount, fee, total — comes verbatim from the server; the
 * buyer authorizes only after seeing the verified breakdown (§45). Status is
 * polled, never assumed; expiry renders with the server's own status.
 */
export function CheckoutScreen() {
  const { id } = useParams<{ id: string }>();
  const online = useOnline();
  const { key, reset } = useIdempotentKey();

  const [checkout, setCheckout] = useState<Checkout | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [phase, setPhase] = useState<Phase>({ kind: 'view' });
  const [payError, setPayError] = useState<string | null>(null);

  const load = useCallback(async () => {
    if (!id) return;
    setLoading(true);
    try {
      const c = await request<Checkout>(`/checkouts/${id}`);
      setCheckout(c);
      setLoadError(null);
    } catch (err) {
      setLoadError(
        err instanceof ApiError
          ? err.status === 404
            ? 'This checkout does not exist or is not available.'
            : err.message
          : 'Could not load this checkout.',
      );
    } finally {
      setLoading(false);
    }
  }, [id]);

  useEffect(() => {
    if (online) void load();
  }, [load, online]);

  // Poll while the checkout is in an unfinished state (§53: status refresh
  // for pending outcomes).
  useEffect(() => {
    if (!online || !checkout) return;
    const status = checkout.status.toUpperCase();
    if (['COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED', 'REFUNDED'].includes(status)) return;
    const t = setInterval(() => void load(), 5000);
    return () => clearInterval(t);
  }, [checkout, load, online]);

  const confirm = async (pinToken: string) => {
    if (!id) return;
    setPayError(null);
    try {
      const payment = await request<PayResponse>(`/checkouts/${id}/confirm`, {
        method: 'POST',
        idempotencyKey: key,
        pinToken,
      });
      setPhase({ kind: 'done', payment });
      void load();
    } catch (err) {
      if (err instanceof ApiError && err.status === 0) {
        // Unknown outcome — the confirm may have landed. Poll shows truth.
        setPhase({ kind: 'view' });
        void load();
        return;
      }
      setPayError(err instanceof ApiError ? err.message : 'Payment could not be completed.');
    }
  };

  const cancel = async () => {
    if (!id) return;
    try {
      await request(`/checkouts/${id}/cancel`, {
        method: 'POST',
        idempotencyKey: key,
      });
      setPhase({ kind: 'cancelled' });
      void load();
    } catch (err) {
      setPayError(err instanceof ApiError ? err.message : 'Could not cancel this checkout.');
    }
  };

  if (!online) return <ScreenState kind="offline" onRetry={() => void load()} />;
  if (loading && !checkout) return <ScreenState kind="loading" />;
  if (loadError || !checkout) {
    return <ScreenState kind="error" message={loadError ?? 'Checkout unavailable.'} onRetry={() => void load()} />;
  }

  const currency = checkout.currency;
  const status = checkout.status.toUpperCase();
  const finished = ['COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED', 'REFUNDED'].includes(status);
  const payable = !finished && phase.kind !== 'done' && phase.kind !== 'cancelled';
  const expired = status === 'EXPIRED' || checkout.expires_at === undefined
    ? status === 'EXPIRED'
    : new Date(checkout.expires_at) < new Date();

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Checkout</h2>
      <div className="faint" style={{ fontSize: '.8rem', marginBottom: 12 }}>
        Verified merchant · amount fixed by AnbarrPay
      </div>

      <div className="card-flat" style={{ padding: '4px 14px' }}>
        <div className="review-row">
          <span className="rv-label muted">Merchant</span>
          <span className="rv-value">{checkout.merchant_name}</span>
        </div>
        {checkout.description && (
          <div className="review-row">
            <span className="rv-label muted">For</span>
            <span className="rv-value">{checkout.description}</span>
          </div>
        )}
        <div className="review-row">
          <span className="rv-label muted">Amount</span>
          <span className="rv-value">
            <Money minor={checkout.amount_minor} currency={currency} />
          </span>
        </div>
        {checkout.fee_minor !== undefined && (
          <div className="review-row">
            <span className="rv-label muted">Fee</span>
            <span className="rv-value">
              <Money minor={checkout.fee_minor} currency={currency} />
            </span>
          </div>
        )}
        {checkout.total_minor !== undefined && (
          <div className="review-row" style={{ fontWeight: 700 }}>
            <span>Total</span>
            <span>
              <Money minor={checkout.total_minor} currency={currency} />
            </span>
          </div>
        )}
        {checkout.expires_at && !finished && (
          <div className="review-row">
            <span className="rv-label muted">Expires</span>
            <span className="rv-value">{new Date(checkout.expires_at).toLocaleString()}</span>
          </div>
        )}
      </div>

      <div style={{ marginTop: 12, display: 'flex', justifyContent: 'center' }}>
        <StatusPill status={checkout.status} />
      </div>

      {expired && (
        <div className="card" style={{ padding: 14, marginTop: 12 }}>
          <p className="muted" style={{ margin: 0, fontSize: '.85rem' }}>
            This checkout request has expired. Ask the merchant for a new one — expired requests
            cannot be paid.
          </p>
        </div>
      )}

      {phase.kind === 'done' ? (
        <div className="pending-state" style={{ marginTop: 12 }}>
          <div className="ring">
            <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="var(--green-700)" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M5 12l5 5 9-11" />
            </svg>
          </div>
          <h2 style={{ margin: 0 }}>Payment authorized</h2>
          <p className="muted" style={{ fontSize: '.85rem', margin: 0 }}>
            Reference {phase.payment.payment_id}. The merchant is notified through their
            dashboard and webhook.
          </p>
          <StatusPill status={phase.payment.status} />
          <button
            type="button"
            className="button button-ghost"
            style={{ marginTop: 14, width: '100%' }}
            onClick={() => {
              reset();
              setPhase({ kind: 'view' });
            }}
          >
            Back to checkout
          </button>
        </div>
      ) : phase.kind === 'cancelled' ? (
        <div className="pending-state" style={{ marginTop: 12 }}>
          <h2 style={{ margin: 0 }}>Checkout cancelled</h2>
          <p className="muted" style={{ fontSize: '.85rem', margin: 0 }}>
            No payment was made. You can close this page.
          </p>
        </div>
      ) : payable ? (
        <>
          {phase.kind === 'confirming' && (
            <div style={{ marginTop: 16 }}>
              <h3 style={{ margin: '0 0 4px', textAlign: 'center' }}>Authorize payment</h3>
              <p className="faint" style={{ fontSize: '.75rem', textAlign: 'center', marginTop: 0 }}>
                Enter your transaction PIN to pay from your AnbarrPay wallet.
              </p>
              <PayAuthPanel
                onSubmit={confirm}
                submitting={false}
                error={payError}
                submitLabel="Pay now"
              />
            </div>
          )}
          {phase.kind === 'view' && (
            <div style={{ marginTop: 16 }}>
              <button
                type="button"
                className="button"
                style={{ width: '100%' }}
                onClick={() => setPhase({ kind: 'confirming' })}
              >
                Review and pay
              </button>
              <button type="button" className="link" style={{ width: '100%', marginTop: 10 }} onClick={() => void cancel()}>
                Cancel this checkout
              </button>
              <p className="faint" style={{ fontSize: '.72rem', marginTop: 10 }}>
                Only pay after checking the merchant name above. AnbarrPay verifies merchants, but
                your authorization completes the payment.
              </p>
            </div>
          )}
        </>
      ) : null}
    </div>
  );
}

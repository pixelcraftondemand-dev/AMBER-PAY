import { useCallback, useEffect, useState } from 'react';
import { useParams } from 'react-router-dom';
import { ApiError } from '../api/client';
import type { Currency, PayLinkResolved, PayResponse } from '../api/types';
import { request } from '../api/requests';
import { Money } from '../components/Money';
import { StatusPill } from '../components/StatusPill';
import { PayAuthPanel } from '../components/PayAuthPanel';
import { ScreenState } from '../components/ScreenState';
import { Keypad } from '../components/Keypad';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

type Phase =
  | { kind: 'view' }
  | { kind: 'amount' }
  | { kind: 'confirming' }
  | { kind: 'done'; payment: PayResponse };

const MAX_AMOUNT_MINOR = 99_999_999_999;

/**
 * Public payment-link page (docs/ux-flows.md §3.5, docs/api.md §15). The link
 * resolves server-side to a verified merchant request; amount, currency and
 * expiry are the server's. Expired/revoked links show the reason and never a
 * payment form. Payer-entered amounts are allowed only when the link says so.
 */
export function PayLink() {
  const { linkId } = useParams<{ linkId: string }>();
  const online = useOnline();
  const { key, reset } = useIdempotentKey();

  const [link, setLink] = useState<PayLinkResolved | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [phase, setPhase] = useState<Phase>({ kind: 'view' });
  const [amountMinor, setAmountMinor] = useState(0);
  const [payError, setPayError] = useState<string | null>(null);

  const load = useCallback(async () => {
    if (!linkId) return;
    setLoading(true);
    try {
      const l = await request<PayLinkResolved>(`/pay/${linkId}`);
      setLink(l);
      setLoadError(null);
    } catch (err) {
      const apiErr = err instanceof ApiError ? err : null;
      setLoadError(
        apiErr && (apiErr.status === 404 || apiErr.status === 410)
          ? apiErr.code === 'revoked' || /revoke/i.test(apiErr.message)
            ? 'This payment link was revoked by the merchant.'
            : 'This payment link has expired or does not exist.'
          : apiErr
            ? apiErr.message
            : 'Could not open this payment link.',
      );
    } finally {
      setLoading(false);
    }
  }, [linkId]);

  useEffect(() => {
    if (online) void load();
  }, [load, online]);

  const pay = async (pinToken: string) => {
    if (!linkId) return;
    setPayError(null);
    try {
      const body: { amount_minor?: number } = {};
      if (link && link.amount_minor === undefined) body.amount_minor = amountMinor;
      const payment = await request<PayResponse>(`/pay/${linkId}/pay`, {
        method: 'POST',
        idempotencyKey: key,
        pinToken,
        body: link && link.amount_minor === undefined ? body : undefined,
      });
      setPhase({ kind: 'done', payment });
    } catch (err) {
      if (err instanceof ApiError && err.status === 0) {
        // Unknown outcome: back to view + poll-like reload; never "failed".
        setPhase({ kind: 'view' });
        void load();
        return;
      }
      setPayError(err instanceof ApiError ? err.message : 'Payment could not be completed.');
    }
  };

  if (!online) return <ScreenState kind="offline" onRetry={() => void load()} />;
  if (loading && !link) return <ScreenState kind="loading" />;
  if (loadError || !link) {
    return <ScreenState kind="error" message={loadError ?? 'Link unavailable.'} onRetry={() => void load()} />;
  }

  const currency: Currency = link.currency ?? 'SLE';
  const inactive = link.status.toUpperCase() !== 'ACTIVE';
  const expired =
    inactive ||
    (link.expires_at !== undefined && new Date(link.expires_at) < new Date());
  const payerAmount = link.amount_minor === undefined;
  const done = phase.kind === 'done';

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <div className="faint" style={{ fontSize: '.8rem', marginBottom: 4 }}>
        Payment request
      </div>
      <h2 style={{ margin: '0 0 12px' }}>{link.merchant_name}</h2>

      <div className="card-flat" style={{ padding: '4px 14px' }}>
        {link.description && (
          <div className="review-row">
            <span className="rv-label muted">For</span>
            <span className="rv-value">{link.description}</span>
          </div>
        )}
        {link.amount_minor !== undefined ? (
          <div className="review-row" style={{ fontWeight: 700 }}>
            <span>Amount</span>
            <span>
              <Money minor={link.amount_minor} currency={currency} />
            </span>
          </div>
        ) : (
          <div className="review-row">
            <span className="rv-label muted">Amount</span>
            <span className="rv-value muted">You choose the amount</span>
          </div>
        )}
        {link.expires_at && !expired && (
          <div className="review-row">
            <span className="rv-label muted">Valid until</span>
            <span className="rv-value">{new Date(link.expires_at).toLocaleString()}</span>
          </div>
        )}
      </div>

      {expired ? (
        <div className="card" style={{ padding: 14, marginTop: 12 }}>
          <p className="muted" style={{ margin: 0, fontSize: '.85rem' }}>
            {inactive && /REVOKE/i.test(link.status.toUpperCase())
              ? 'This payment request was revoked by the merchant and cannot be paid.'
              : 'This payment request has expired and cannot be paid. Ask for a fresh link.'}
          </p>
        </div>
      ) : done ? (
        <div className="pending-state" style={{ marginTop: 12 }}>
          <div className="ring">
            <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="var(--green-700)" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M5 12l5 5 9-11" />
            </svg>
          </div>
          <h2 style={{ margin: 0 }}>Payment authorized</h2>
          <p className="muted" style={{ fontSize: '.85rem', margin: 0 }}>
            Reference {phase.payment.payment_id}. {link.merchant_name} is notified of your payment.
          </p>
          <StatusPill status={phase.payment.status} />
          <button
            type="button"
            className="button button-ghost"
            style={{ marginTop: 14, width: '100%' }}
            onClick={() => {
              reset();
              setAmountMinor(0);
              setPhase({ kind: 'view' });
            }}
          >
            Back
          </button>
        </div>
      ) : phase.kind === 'amount' || phase.kind === 'confirming' ? (
        <div style={{ marginTop: 16 }}>
          {payerAmount && phase.kind === 'amount' && (
            <>
              <div className="amount-display" style={{ padding: '10px 0 6px' }}>
                <span className="cur">{currency}</span>{' '}
                <span className="num">
                  {(amountMinor / 100).toLocaleString(undefined, { maximumFractionDigits: 2 })}
                </span>
              </div>
              <Keypad
                onDigit={(d) => setAmountMinor((a) => Math.min(a * 10 + d, MAX_AMOUNT_MINOR))}
                onBackspace={() => setAmountMinor((a) => Math.floor(a / 10))}
              />
              <button
                type="button"
                className="button"
                style={{ width: '100%', marginTop: 12 }}
                disabled={amountMinor <= 0}
                onClick={() => setPhase({ kind: 'confirming' })}
              >
                Continue
              </button>
              <button
                type="button"
                className="link"
                style={{ width: '100%', marginTop: 10 }}
                onClick={() => setPhase({ kind: 'view' })}
              >
                ← Back
              </button>
            </>
          )}
          {phase.kind === 'confirming' && (
            <>
              <h3 style={{ margin: '0 0 4px', textAlign: 'center' }}>Authorize payment</h3>
              <p className="faint" style={{ fontSize: '.75rem', textAlign: 'center', marginTop: 0 }}>
                {payerAmount
                  ? `You chose ${formatChosen(amountMinor, currency)}. Enter your transaction PIN.`
                  : 'Enter your transaction PIN to pay from your AnbarrPay wallet.'}
              </p>
              <PayAuthPanel
                onSubmit={pay}
                submitting={false}
                error={payError}
                submitLabel="Pay now"
              />
              {payerAmount && (
                <button
                  type="button"
                  className="link"
                  style={{ width: '100%', marginTop: 10 }}
                  onClick={() => setPhase({ kind: 'amount' })}
                >
                  ← Change amount
                </button>
              )}
            </>
          )}
        </div>
      ) : (
        <button
          type="button"
          className="button"
          style={{ width: '100%', marginTop: 16 }}
          onClick={() => setPhase(payerAmount ? { kind: 'amount' } : { kind: 'confirming' })}
        >
          Pay with AnbarrPay
        </button>
      )}
    </div>
  );
}

function formatChosen(minor: number, currency: Currency): string {
  return `${currency} ${(minor / 100).toFixed(2)}`;
}

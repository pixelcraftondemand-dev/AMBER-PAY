import { useState } from 'react';
import { ApiError } from '../api/client';
import type { Currency, MoneyRequest } from '../api/types';
import { request } from '../api/requests';
import { Money } from '../components/Money';
import { ScreenState } from '../components/ScreenState';
import { Keypad } from '../components/Keypad';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

const MAX_AMOUNT_MINOR = 99_999_999_999;

/**
 * Receive money (docs/api.md §24): create a payment request against a
 * counterparty and manage incoming/outgoing requests. Fulfilling delegates to
 * the transfer path server-side — the client only calls the endpoint.
 */
export function Receive() {
  const online = useOnline();
  const query = useApiQuery<MoneyRequest[]>(online ? '/requests' : null);
  const { key, reset } = useIdempotentKey();

  const [mode, setMode] = useState<'list' | 'create'>('list');
  const [to, setTo] = useState('');
  const [currency, setCurrency] = useState<Currency>('SLE');
  const [amountMinor, setAmountMinor] = useState(0);
  const [note, setNote] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);

  const emailOrPhoneValid =
    /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(to.trim()) || /^\+?[0-9]{7,15}$/.test(to.trim());

  const create = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      await request<MoneyRequest>('/requests', {
        method: 'POST',
        idempotencyKey: key,
        body: {
          to_email_or_phone: to.trim(),
          amount_minor: amountMinor,
          currency,
          note: note.trim() || undefined,
        },
      });
      reset();
      setTo('');
      setAmountMinor(0);
      setNote('');
      setMode('list');
      query.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not create the request. Try again.');
    } finally {
      setPending(false);
    }
  };

  const act = async (path: string) => {
    setActionError(null);
    try {
      await request(path, { method: 'POST', idempotencyKey: key });
      query.reload();
    } catch (err) {
      setActionError(err instanceof ApiError ? err.message : 'Action failed. Try again.');
    }
  };

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const requests = query.state.data;
  const incoming = requests.filter((r) => r.direction === 'incoming' && r.status === 'PENDING');

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline' }}>
        <h2 style={{ margin: '0 0 12px' }}>Requests</h2>
        <button
          type="button"
          className="link"
          onClick={() => setMode(mode === 'list' ? 'create' : 'list')}
        >
          {mode === 'list' ? '+ New request' : '← Back to list'}
        </button>
      </div>

      {mode === 'create' ? (
        <div className="card" style={{ padding: 14 }}>
          <label style={{ marginBottom: 12 }}>
            From (email or phone)
            <input
              value={to}
              onChange={(e) => setTo(e.target.value)}
              placeholder="name@example.com or +232 76 000000"
              autoComplete="off"
            />
          </label>
          <label style={{ marginBottom: 4 }}>
            Currency
            <select value={currency} onChange={(e) => setCurrency(e.target.value as Currency)}>
              <option value="SLE">SLE — Sierra Leone</option>
              <option value="USD">USD</option>
            </select>
          </label>
          <div style={{ margin: '12px 0' }}>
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
          </div>
          <label style={{ marginBottom: 12 }}>
            Note (optional)
            <input value={note} onChange={(e) => setNote(e.target.value)} maxLength={140} />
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
            disabled={!emailOrPhoneValid || amountMinor <= 0 || pending}
            onClick={() => void create()}
          >
            {pending ? 'Sending…' : 'Request money'}
          </button>
        </div>
      ) : (
        <>
          {actionError && (
            <p className="form-error" role="alert">
              {actionError}
            </p>
          )}
          {requests.length === 0 ? (
            <p className="empty-note">
              No money requests yet. Create one and the payer confirms it on their side.
            </p>
          ) : (
            <>
              {incoming.length > 0 && (
                <>
                  <div className="group-label">To pay</div>
                  {incoming.map((r) => (
                    <div key={r.id} className="set-row">
                      <div className="left">
                        <span className="ic" aria-hidden>
                          {r.counterparty.slice(0, 2).toUpperCase()}
                        </span>
                        <div>
                          <div className="lbl">{r.counterparty} requests</div>
                          <div className="sub">
                            <Money minor={r.amount_minor} currency={r.currency} />
                            {r.note ? ` · ${r.note}` : ''}
                          </div>
                        </div>
                      </div>
                      <div style={{ display: 'flex', gap: 8 }}>
                        <button
                          type="button"
                          className="link"
                          onClick={() => void act(`/requests/${r.id}/fulfill`)}
                        >
                          Pay
                        </button>
                        <button
                          type="button"
                          className="link"
                          onClick={() => void act(`/requests/${r.id}/decline`)}
                        >
                          Decline
                        </button>
                      </div>
                    </div>
                  ))}
                </>
              )}
              <div className="group-label">History</div>
              {requests
                .filter((r) => !(r.direction === 'incoming' && r.status === 'PENDING'))
                .map((r) => (
                  <div key={r.id} className="set-row">
                    <div className="left">
                      <span className="ic" aria-hidden>
                        {r.direction === 'outgoing' ? '→' : '←'}
                      </span>
                      <div>
                        <div className="lbl">
                          {r.direction === 'outgoing' ? `To ${r.counterparty}` : `From ${r.counterparty}`}
                        </div>
                        <div className="sub">{new Date(r.created_at).toLocaleString()}</div>
                      </div>
                    </div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                      <span className="muted" style={{ fontSize: '.85rem' }}>
                        <Money minor={r.amount_minor} currency={r.currency} />
                      </span>
                      <span className={`pill ${r.status === 'FULFILLED' ? 'pill-completed' : r.status === 'PENDING' ? 'pill-pending' : 'pill-failed'} pill-sm`}>
                        {r.status}
                      </span>
                      {r.direction === 'outgoing' && r.status === 'PENDING' && (
                        <button
                          type="button"
                          className="link"
                          onClick={() => void act(`/requests/${r.id}/cancel`)}
                        >
                          Cancel
                        </button>
                      )}
                    </div>
                  </div>
                ))}
            </>
          )}
        </>
      )}
    </div>
  );
}

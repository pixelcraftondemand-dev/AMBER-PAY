import { useState } from 'react';
import { ApiError } from '../api/client';
import type { Dispute, Wallet } from '../api/types';
import { request } from '../api/requests';
import { Money } from '../components/Money';
import { ScreenState } from '../components/ScreenState';
import { ConfirmSheet } from '../components/ConfirmSheet';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

/**
 * Admin console (docs/ux-flows.md §1 /admin/*, docs/api.md §10). Role-gated
 * server-side; a non-admin caller simply gets 403s, which render as the
 * standard error state — the UI reveals nothing about other users' data
 * beyond what the server returns.
 *
 * Available sections mirror the documented endpoints: users, transactions,
 * reconciliations, adjustments. Fraud-rule editing and velocity-limit config
 * wait for those endpoints to exist (docs/api.md §10 lists them) and are not
 * simulated here.
 */
type Tab = 'users' | 'transactions' | 'reconciliations' | 'adjustments';

interface AdminUser {
  id: string;
  email?: string;
  phone?: string;
  full_name: string;
  status: string;
  kyc_status: string;
}

interface AdminTransaction {
  journal_id: string;
  journal_type: string;
  amount_minor: number;
  currency: string;
  created_at: string;
  state: string;
}

interface ReconciliationRun {
  id: string;
  rail: string;
  period: string;
  status: string;
  matched: number;
  exceptions: number;
  started_at: string;
}

export function Admin() {
  const online = useOnline();
  const { key, reset } = useIdempotentKey();
  const [tab, setTab] = useState<Tab>('users');
  const [q, setQ] = useState('');
  const [searched, setSearched] = useState(false);

  const usersQuery = useApiQuery<AdminUser[]>(
    online && tab === 'users' && searched && q.trim()
      ? `/admin/users?q=${encodeURIComponent(q.trim())}`
      : null,
  );
  const txQuery = useApiQuery<AdminTransaction[]>(
    online && tab === 'transactions' && q.trim()
      ? `/admin/transactions?q=${encodeURIComponent(q.trim())}`
      : null,
  );
  const reconQuery = useApiQuery<ReconciliationRun[]>(
    online && tab === 'reconciliations' ? '/admin/reconciliations' : null,
  );

  const [suspendTarget, setSuspendTarget] = useState<AdminUser | null>(null);
  const [busy, setBusy] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);

  // Adjustment form (two-approver rule enforced server-side).
  const [adjWallet, setAdjWallet] = useState('');
  const [adjAmount, setAdjAmount] = useState('');
  const [adjReason, setAdjReason] = useState('');
  const [adjNote, setAdjNote] = useState<string | null>(null);

  const suspend = async () => {
    if (!suspendTarget || busy) return;
    setBusy(true);
    setActionError(null);
    try {
      await request(`/admin/users/${suspendTarget.id}/suspend`, {
        method: 'POST',
        idempotencyKey: key,
        body: {},
      });
      setSuspendTarget(null);
      usersQuery.reload();
    } catch (err) {
      setActionError(err instanceof ApiError ? err.message : 'Action failed.');
      setSuspendTarget(null);
    } finally {
      setBusy(false);
    }
  };

  const runRecon = async () => {
    if (busy) return;
    setBusy(true);
    setActionError(null);
    try {
      await request('/admin/reconciliations/run', {
        method: 'POST',
        idempotencyKey: key,
        body: {},
      });
      reconQuery.reload();
    } catch (err) {
      setActionError(err instanceof ApiError ? err.message : 'Could not start the run.');
    } finally {
      setBusy(false);
    }
  };

  const submitAdjustment = async () => {
    if (busy) return;
    setBusy(true);
    setActionError(null);
    try {
      await request('/admin/adjustments', {
        method: 'POST',
        idempotencyKey: key,
        body: {
          wallet_id: adjWallet.trim(),
          amount_minor: Math.round(Number(adjAmount) * 100),
          reason: adjReason.trim(),
        },
      });
      setAdjNote('Adjustment submitted — it executes once the second approver confirms.');
      setAdjWallet('');
      setAdjAmount('');
      setAdjReason('');
      reset();
    } catch (err) {
      setAdjNote(err instanceof ApiError ? err.message : 'Could not submit the adjustment.');
    } finally {
      setBusy(false);
    }
  };

  if (!online) return <ScreenState kind="offline" />;

  const tabs: { key: Tab; label: string }[] = [
    { key: 'users', label: 'Users' },
    { key: 'transactions', label: 'Transactions' },
    { key: 'reconciliations', label: 'Reconciliation' },
    { key: 'adjustments', label: 'Adjustments' },
  ];

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Admin</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Operations console — role-gated. If you lack the role, actions fail with the server's own
        error.
      </p>

      <div className="chiprow" role="tablist" aria-label="Admin sections">
        {tabs.map((t) => (
          <button
            key={t.key}
            type="button"
            role="tab"
            aria-selected={tab === t.key}
            className={`chip${tab === t.key ? ' active' : ''}`}
            onClick={() => setTab(t.key)}
          >
            {t.label}
          </button>
        ))}
      </div>

      {actionError && (
        <p className="form-error" role="alert">
          {actionError}
        </p>
      )}

      {tab === 'users' && (
        <>
          <label style={{ marginTop: 12 }}>
            Search users
            <input
              value={q}
              onChange={(e) => setQ(e.target.value)}
              placeholder="Email, phone, or name"
              onKeyDown={(e) => {
                if (e.key === 'Enter') setSearched(true);
              }}
            />
          </label>
          <button
            type="button"
            className="button button-ghost"
            style={{ width: '100%', marginTop: 8 }}
            onClick={() => setSearched(true)}
          >
            Search
          </button>
          {usersQuery.state.kind === 'ready' &&
            (usersQuery.state.data.length === 0 ? (
              <p className="empty-note" style={{ marginTop: 12 }}>
                No matching users.
              </p>
            ) : (
              usersQuery.state.data.map((u) => (
                <div key={u.id} className="set-row">
                  <div className="left">
                    <span className="ic" aria-hidden>
                      {u.full_name.slice(0, 2).toUpperCase()}
                    </span>
                    <div>
                      <div className="lbl">{u.full_name}</div>
                      <div className="sub">
                        {u.email ?? u.phone ?? u.id.slice(0, 8)} · KYC {u.kyc_status}
                      </div>
                    </div>
                  </div>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                    <span className={`pill ${u.status === 'active' ? 'pill-completed' : 'pill-failed'} pill-sm`}>
                      {u.status}
                    </span>
                    <button type="button" className="link" onClick={() => setSuspendTarget(u)}>
                      Suspend
                    </button>
                  </div>
                </div>
              ))
            ))}
        </>
      )}

      {tab === 'transactions' && (
        <>
          <label style={{ marginTop: 12 }}>
            Search journals
            <input
              value={q}
              onChange={(e) => setQ(e.target.value)}
              placeholder="Journal or wallet id"
              onKeyDown={(e) => {
                if (e.key === 'Enter') setTab('transactions');
              }}
            />
          </label>
          <p className="faint" style={{ fontSize: '.72rem' }}>
            Enter a query and press Enter to search the ledger's journals.
          </p>
          {txQuery.state.kind === 'ready' &&
            (txQuery.state.data.length === 0 ? (
              <p className="empty-note">No matching journals.</p>
            ) : (
              txQuery.state.data.map((t) => (
                <div key={t.journal_id} className="set-row">
                  <div className="left">
                    <span className="ic" aria-hidden>
                      {t.journal_type.slice(0, 2).toUpperCase()}
                    </span>
                    <div>
                      <div className="lbl">
                        <Money minor={t.amount_minor} currency={t.currency as 'SLE'} />{' '}
                        {t.journal_type}
                      </div>
                      <div className="sub">
                        {t.journal_id.slice(0, 8)} · {new Date(t.created_at).toLocaleString()}
                      </div>
                    </div>
                  </div>
                  <span className={`pill ${t.state === 'COMPLETED' ? 'pill-completed' : 'pill-pending'} pill-sm`}>
                    {t.state}
                  </span>
                </div>
              ))
            ))}
        </>
      )}

      {tab === 'reconciliations' && (
        <>
          <button
            type="button"
            className="button button-ghost"
            style={{ width: '100%', marginTop: 12 }}
            disabled={busy}
            onClick={() => void runRecon()}
          >
            Trigger on-demand run
          </button>
          {reconQuery.state.kind === 'ready' &&
            (reconQuery.state.data.length === 0 ? (
              <p className="empty-note">No reconciliation runs yet.</p>
            ) : (
              reconQuery.state.data.map((r) => (
                <div key={r.id} className="set-row">
                  <div className="left">
                    <span className="ic" aria-hidden>
                      {r.rail.slice(0, 2).toUpperCase()}
                    </span>
                    <div>
                      <div className="lbl">
                        {r.rail} · {r.period}
                      </div>
                      <div className="sub">
                        {r.matched} matched · {r.exceptions} exceptions ·{' '}
                        {new Date(r.started_at).toLocaleString()}
                      </div>
                    </div>
                  </div>
                  <span
                    className={`pill ${r.status === 'COMPLETED' ? 'pill-completed' : 'pill-pending'} pill-sm`}
                  >
                    {r.status}
                  </span>
                </div>
              ))
            ))}
        </>
      )}

      {tab === 'adjustments' && (
        <div className="card" style={{ padding: 14, marginTop: 12 }}>
          <p className="muted" style={{ fontSize: '.85rem' }}>
            Manual corrections post as journals and require <strong>two approvers</strong>. The
            adjustment executes only after the second confirmation — never submit one casually.
          </p>
          <label>
            Wallet ID
            <input value={adjWallet} onChange={(e) => setAdjWallet(e.target.value)} />
          </label>
          <label>
            Amount (SLE, negative to debit)
            <input
              value={adjAmount}
              onChange={(e) => setAdjAmount(e.target.value)}
              inputMode="decimal"
            />
          </label>
          <label>
            Reason (audited)
            <input value={adjReason} onChange={(e) => setAdjReason(e.target.value)} maxLength={200} />
          </label>
          <button
            type="button"
            className="button"
            style={{ width: '100%' }}
            disabled={!adjWallet.trim() || !adjAmount || !adjReason.trim() || busy}
            onClick={() => void submitAdjustment()}
          >
            {busy ? 'Submitting…' : 'Submit adjustment'}
          </button>
          {adjNote && (
            <p className="muted" role="status" style={{ fontSize: '.8rem' }}>
              {adjNote}
            </p>
          )}
        </div>
      )}

      <ConfirmSheet
        open={suspendTarget !== null}
        title="Suspend user"
        body={`Suspend ${suspendTarget?.full_name ?? ''}? Their wallet transactions stop immediately. This is logged and reversible only by an admin.`}
        confirmLabel={busy ? 'Suspending…' : 'Suspend'}
        onConfirm={() => void suspend()}
        onCancel={() => setSuspendTarget(null)}
      />
    </div>
  );
}

// Disputes are also administered from here eventually; the type import keeps
// the shape aligned with the user-facing case list.
export type AdminDispute = Dispute;
export type AdminWalletRef = Wallet;

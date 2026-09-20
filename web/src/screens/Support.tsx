import { useState } from 'react';
import { ApiError } from '../api/client';
import type { SupportTicket, SupportTicketDetail } from '../api/types';
import { request } from '../api/requests';
import { ScreenState } from '../components/ScreenState';
import { ConfirmSheet } from '../components/ConfirmSheet';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

const CATEGORIES = [
  { value: 'general', label: 'General question' },
  { value: 'transaction', label: 'Problem with a transaction' },
  { value: 'account', label: 'Account & sign-in' },
  { value: 'merchant', label: 'Merchant payments' },
];

/**
 * Support (docs/ux-flows.md §1 /support): tickets + in-app help. Case
 * identifiers and statuses come from the server; nothing is answered
 * client-side that the support team must own.
 */
export function Support() {
  const online = useOnline();
  const tickets = useApiQuery<SupportTicket[]>(online ? '/support/tickets' : null);
  const { key, reset } = useIdempotentKey();

  const [view, setView] = useState<{ kind: 'list' } | { kind: 'detail'; id: string }>({ kind: 'list' });
  const detail = useApiQuery<SupportTicketDetail>(
    online && view.kind === 'detail' ? `/support/tickets/${view.id}` : null,
  );

  const [createOpen, setCreateOpen] = useState(false);
  const [subject, setSubject] = useState('');
  const [category, setCategory] = useState(CATEGORIES[0].value);
  const [body, setBody] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const [reply, setReply] = useState('');
  const [replying, setReplying] = useState(false);

  const create = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      await request<SupportTicket>('/support/tickets', {
        method: 'POST',
        idempotencyKey: key,
        body: { subject: subject.trim(), category, body: body.trim() },
      });
      setCreateOpen(false);
      setSubject('');
      setBody('');
      reset();
      tickets.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not open the ticket. Try again.');
    } finally {
      setPending(false);
    }
  };

  const sendReply = async () => {
    if (view.kind !== 'detail' || replying || !reply.trim()) return;
    setReplying(true);
    setError(null);
    try {
      await request(`/support/tickets/${view.id}/messages`, {
        method: 'POST',
        idempotencyKey: key,
        body: { body: reply.trim() },
      });
      setReply('');
      reset();
      detail.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not send. Try again.');
    } finally {
      setReplying(false);
    }
  };

  if (!online) return <ScreenState kind="offline" />;
  if (view.kind === 'detail') {
    if (detail.state.kind === 'loading') return <ScreenState kind="loading" />;
    if (detail.state.kind === 'error') {
      return <ScreenState kind="error" message={detail.state.message} onRetry={detail.reload} />;
    }
    const t = detail.state.data;
    const open = t.status !== 'RESOLVED';
    return (
      <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
        <button type="button" className="link" onClick={() => setView({ kind: 'list' })}>
          ← All tickets
        </button>
        <h2 style={{ margin: '10px 0 4px' }}>{t.subject}</h2>
        <p className="muted" style={{ fontSize: '.8rem' }}>
          {t.category?.replace(/_/g, ' ')} · opened {new Date(t.created_at).toLocaleString()}
        </p>
        <span className={`pill ${t.status === 'RESOLVED' ? 'pill-completed' : 'pill-pending'} pill-sm`}>
          {t.status}
        </span>

        <div className="group-label" style={{ marginTop: 16 }}>Conversation</div>
        {t.messages.length === 0 ? (
          <p className="empty-note">No messages yet.</p>
        ) : (
          t.messages.map((m) => (
            <div key={m.id} className="card" style={{ padding: 12, marginBottom: 8 }}>
              <div className="faint" style={{ fontSize: '.72rem' }}>
                {m.author === 'user' ? 'You' : 'Support'} · {new Date(m.created_at).toLocaleString()}
              </div>
              <p style={{ margin: '4px 0 0', fontSize: '.85rem' }}>{m.body}</p>
            </div>
          ))
        )}

        {open && (
          <>
            <label style={{ marginTop: 12 }}>
              Reply
              <textarea
                value={reply}
                onChange={(e) => setReply(e.target.value)}
                rows={3}
                maxLength={2000}
                style={{ font: 'inherit', padding: '.6rem .75rem', borderRadius: 'var(--radius-m)', border: '1px solid var(--color-border)', width: '100%' }}
              />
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
              disabled={!reply.trim() || replying}
              onClick={() => void sendReply()}
            >
              {replying ? 'Sending…' : 'Send reply'}
            </button>
          </>
        )}
      </div>
    );
  }

  if (tickets.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (tickets.state.kind === 'error') {
    return <ScreenState kind="error" message={tickets.state.message} onRetry={tickets.reload} />;
  }

  const list = tickets.state.data;

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline' }}>
        <h2 style={{ margin: '0 0 12px' }}>Support</h2>
        <button type="button" className="link" onClick={() => setCreateOpen(true)}>
          + New ticket
        </button>
      </div>

      <div className="card" style={{ padding: 14, marginBottom: 12 }}>
        <div className="group-label" style={{ marginTop: 0 }}>Quick help</div>
        <ul className="muted" style={{ fontSize: '.85rem', margin: 0, paddingLeft: 18 }}>
          <li>Transfer pending? It usually confirms within seconds — check Activity before contacting us.</li>
          <li>To dispute a payment, open it in Activity and choose "Report a problem".</li>
          <li>Lost your phone? Freeze your account in Security, then sign out other sessions.</li>
        </ul>
      </div>

      {list.length === 0 ? (
        <p className="empty-note">No tickets yet.</p>
      ) : (
        list.map((t) => (
          <div
            key={t.id}
            className="set-row"
            role="button"
            tabIndex={0}
            style={{ cursor: 'pointer' }}
            onClick={() => setView({ kind: 'detail', id: t.id })}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                setView({ kind: 'detail', id: t.id });
              }
            }}
          >
            <div className="left">
              <span className="ic" aria-hidden>
                {t.category?.slice(0, 2).toUpperCase() ?? '?'}
              </span>
              <div>
                <div className="lbl">{t.subject}</div>
                <div className="sub">Opened {new Date(t.created_at).toLocaleDateString()}</div>
              </div>
            </div>
            <span className={`pill ${t.status === 'RESOLVED' ? 'pill-completed' : 'pill-pending'} pill-sm`}>
              {t.status}
            </span>
          </div>
        ))
      )}

      <ConfirmSheet
        open={createOpen}
        title="New support ticket"
        body="Describe what happened. Never include your PIN or password — support will never ask for them."
        confirmLabel={pending ? 'Sending…' : 'Open ticket'}
        onConfirm={() => void create()}
        onCancel={() => {
          setCreateOpen(false);
          setError(null);
        }}
      >
        <label style={{ marginBottom: 10 }}>
          Subject
          <input value={subject} onChange={(e) => setSubject(e.target.value)} maxLength={120} />
        </label>
        <label style={{ marginBottom: 10 }}>
          Category
          <select value={category} onChange={(e) => setCategory(e.target.value)}>
            {CATEGORIES.map((c) => (
              <option key={c.value} value={c.value}>
                {c.label}
              </option>
            ))}
          </select>
        </label>
        <label>
          What happened?
          <textarea
            value={body}
            onChange={(e) => setBody(e.target.value)}
            rows={4}
            maxLength={2000}
            style={{ font: 'inherit', padding: '.6rem .75rem', borderRadius: 'var(--radius-m)', border: '1px solid var(--color-border)', width: '100%' }}
          />
        </label>
        {error && (
          <p className="form-error" role="alert" style={{ marginBottom: 0 }}>
            {error}
          </p>
        )}
      </ConfirmSheet>
    </div>
  );
}

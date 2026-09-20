import { useState } from 'react';
import { ApiError } from '../api/client';
import type { BusinessApproval, BusinessMember } from '../api/types';
import { request } from '../api/requests';
import { Money } from '../components/Money';
import { ScreenState } from '../components/ScreenState';
import { ConfirmSheet } from '../components/ConfirmSheet';
import { verifyPin } from '../api/pin';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

/**
 * Business accounts (docs/ux-flows.md §3.6 / §48): members + the approval
 * queue. The client renders only what the server's role check permits;
 * approver identity is confirmed server-side by role + PIN.
 */
export function Business() {
  const online = useOnline();
  const members = useApiQuery<BusinessMember[]>(online ? '/business/members' : null);
  const approvals = useApiQuery<BusinessApproval[]>(online ? '/business/approvals' : null);
  const { key, reset } = useIdempotentKey();

  const [inviteOpen, setInviteOpen] = useState(false);
  const [inviteEmail, setInviteEmail] = useState('');
  const [inviteRole, setInviteRole] = useState('member');
  const [invitePin, setInvitePin] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const [rejectTarget, setRejectTarget] = useState<BusinessApproval | null>(null);
  const [rejectReason, setRejectReason] = useState('');
  const [busy, setBusy] = useState(false);

  const invite = async () => {
    if (pending) return;
    setPending(true);
    setError(null);
    try {
      const token = await verifyPin(invitePin);
      await request('/business/members/invite', {
        method: 'POST',
        idempotencyKey: key,
        pinToken: token,
        body: { email: inviteEmail.trim(), role: inviteRole },
      });
      setInviteOpen(false);
      setInviteEmail('');
      setInvitePin('');
      reset();
      members.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Could not send the invite. Try again.');
    } finally {
      setPending(false);
    }
  };

  const act = async (approval: BusinessApproval, action: 'approve' | 'reject') => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await request(`/business/approvals/${approval.id}/${action}`, {
        method: 'POST',
        idempotencyKey: key,
        body: action === 'reject' ? { reason: rejectReason.trim() || undefined } : undefined,
      });
      setRejectTarget(null);
      setRejectReason('');
      approvals.reload();
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Action failed. Try again.');
    } finally {
      setBusy(false);
    }
  };

  if (!online) return <ScreenState kind="offline" />;
  if (members.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (members.state.kind === 'error') {
    return <ScreenState kind="error" message={members.state.message} onRetry={members.reload} />;
  }

  const memberList = members.state.data;
  const queue =
    approvals.state.kind === 'ready'
      ? approvals.state.data.filter((a) => a.status === 'PENDING_APPROVAL')
      : [];
  const history =
    approvals.state.kind === 'ready'
      ? approvals.state.data.filter((a) => a.status !== 'PENDING_APPROVAL')
      : [];

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>Business</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        Members, roles, and the payment approval queue.
      </p>
      {error && (
        <p className="form-error" role="alert">
          {error}
        </p>
      )}

      <div className="group-label">Approval queue</div>
      {approvals.state.kind === 'error' ? (
        <p className="muted" style={{ fontSize: '.8rem' }}>
          {approvals.state.message}
        </p>
      ) : queue.length === 0 ? (
        <p className="empty-note">Nothing waiting for approval.</p>
      ) : (
        queue.map((a) => (
          <div key={a.id} className="set-row">
            <div className="left">
              <span className="ic" aria-hidden>
                {a.currency.slice(0, 1)}
              </span>
              <div>
                <div className="lbl">
                  <Money minor={a.amount_minor} currency={a.currency} /> to {a.recipient}
                </div>
                <div className="sub">
                  {a.created_by_name ? `Requested by ${a.created_by_name}` : 'Requested'} ·{' '}
                  {new Date(a.created_at).toLocaleString()}
                  {a.note ? ` · ${a.note}` : ''}
                </div>
              </div>
            </div>
            <div style={{ display: 'flex', gap: 8 }}>
              <button
                type="button"
                className="link"
                disabled={busy}
                onClick={() => void act(a, 'approve')}
              >
                Approve
              </button>
              <button
                type="button"
                className="link"
                disabled={busy}
                onClick={() => setRejectTarget(a)}
              >
                Reject
              </button>
            </div>
          </div>
        ))
      )}

      <div className="group-label">Members</div>
      {memberList.map((m) => (
        <div key={m.user_id} className="set-row">
          <div className="left">
            <span className="ic" aria-hidden>
              {(m.name ?? m.email ?? '?').slice(0, 2).toUpperCase()}
            </span>
            <div>
              <div className="lbl">{m.name ?? m.email ?? m.user_id.slice(0, 8)}</div>
              <div className="sub">{m.role}</div>
            </div>
          </div>
          <span className={`pill ${m.status === 'active' ? 'pill-completed' : 'pill-pending'} pill-sm`}>
            {m.status}
          </span>
        </div>
      ))}
      <button
        type="button"
        className="button button-ghost"
        style={{ width: '100%', marginTop: 8 }}
        onClick={() => setInviteOpen(true)}
      >
        Invite member
      </button>

      {history.length > 0 && (
        <>
          <div className="group-label">Recent decisions</div>
          {history.slice(0, 10).map((a) => (
            <div key={a.id} className="set-row">
              <div className="left">
                <span className="ic" aria-hidden>
                  {a.currency.slice(0, 1)}
                </span>
                <div>
                  <div className="lbl">
                    <Money minor={a.amount_minor} currency={a.currency} /> to {a.recipient}
                  </div>
                  <div className="sub">{new Date(a.created_at).toLocaleString()}</div>
                </div>
              </div>
              <span
                className={`pill ${a.status === 'REJECTED' ? 'pill-failed' : 'pill-completed'} pill-sm`}
              >
                {a.status}
              </span>
            </div>
          ))}
        </>
      )}

      <ConfirmSheet
        open={inviteOpen}
        title="Invite member"
        body="They receive an email invite. Roles decide what they can do — approvers can release payments."
        confirmLabel={pending ? 'Sending…' : 'Send invite'}
        onConfirm={() => void invite()}
        onCancel={() => {
          setInviteOpen(false);
          setError(null);
        }}
      >
        <label style={{ marginBottom: 10 }}>
          Email
          <input
            value={inviteEmail}
            onChange={(e) => setInviteEmail(e.target.value)}
            type="email"
            inputMode="email"
          />
        </label>
        <label style={{ marginBottom: 10 }}>
          Role
          <select value={inviteRole} onChange={(e) => setInviteRole(e.target.value)}>
            <option value="member">Member (create payments)</option>
            <option value="admin">Admin (approve + manage)</option>
          </select>
        </label>
        <label>
          Your PIN (sensitive action)
          <input
            value={invitePin}
            onChange={(e) => setInvitePin(e.target.value.replace(/\D/g, '').slice(0, 6))}
            inputMode="numeric"
            type="password"
            autoComplete="off"
          />
        </label>
        {error && (
          <p className="form-error" role="alert" style={{ marginBottom: 0 }}>
            {error}
          </p>
        )}
      </ConfirmSheet>

      <ConfirmSheet
        open={rejectTarget !== null}
        title="Reject payment"
        body="The requester is notified with your reason. The payment will not execute."
        confirmLabel={busy ? 'Rejecting…' : 'Reject'}
        onConfirm={() => rejectTarget && void act(rejectTarget, 'reject')}
        onCancel={() => {
          setRejectTarget(null);
          setRejectReason('');
        }}
      >
        <label>
          Reason (optional)
          <input value={rejectReason} onChange={(e) => setRejectReason(e.target.value)} maxLength={200} />
        </label>
      </ConfirmSheet>
    </div>
  );
}

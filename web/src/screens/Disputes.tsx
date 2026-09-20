import { useRef, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ApiError } from '../api/client';
import type { Dispute, DisputeDetail } from '../api/types';
import { request } from '../api/requests';
import { ScreenState } from '../components/ScreenState';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

function statusPill(status: string) {
  if (status === 'RESOLVED_CUSTOMER_WINS') return <span className="pill pill-completed">Resolved in your favor</span>;
  if (status === 'RESOLVED_MERCHANT_WINS') return <span className="pill pill-failed">Resolved</span>;
  if (status === 'REJECTED' || status === 'CANCELLED') return <span className="pill pill-failed">{status}</span>;
  return <span className="pill pill-pending">{status.replace(/_/g, ' ')}</span>;
}

/** /disputes — the user's case list. */
export function Disputes() {
  const online = useOnline();
  const query = useApiQuery<Dispute[]>(online ? '/disputes' : null);
  const navigate = useNavigate();

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const disputes = query.state.data;

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 8px' }}>Disputes</h2>
      {disputes.length === 0 ? (
        <p className="empty-note">
          No disputes. To open one, go to the transaction in your activity and choose "Report a
          problem".
        </p>
      ) : (
        disputes.map((d) => (
          <div
            key={d.id}
            className="set-row"
            role="button"
            tabIndex={0}
            style={{ cursor: 'pointer' }}
            onClick={() => navigate(`/disputes/${d.id}`)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                navigate(`/disputes/${d.id}`);
              }
            }}
          >
            <div className="left">
              <span className="ic" aria-hidden>
                {d.reason.slice(0, 2).toUpperCase()}
              </span>
              <div>
                <div className="lbl">Case {d.case_number}</div>
                <div className="sub">
                  {d.reason.replace(/_/g, ' ')} · opened {new Date(d.created_at).toLocaleDateString()}
                </div>
              </div>
            </div>
            {statusPill(d.status)}
          </div>
        ))
      )}
    </div>
  );
}

/** /disputes/:id — case detail: thread, evidence upload, status. */
export function DisputeDetail() {
  const { id } = useParams<{ id: string }>();
  const online = useOnline();
  const query = useApiQuery<DisputeDetail>(online && id ? `/disputes/${id}` : null);
  const { key, reset } = useIdempotentKey();

  const [message, setMessage] = useState('');
  const [sending, setSending] = useState(false);
  const [sendError, setSendError] = useState<string | null>(null);
  const [file, setFile] = useState<File | null>(null);
  const [uploading, setUploading] = useState(false);
  const [uploadNote, setUploadNote] = useState<string | null>(null);
  const fileInput = useRef<HTMLInputElement>(null);

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const dispute = query.state.data;
  const open = !['RESOLVED_CUSTOMER_WINS', 'RESOLVED_MERCHANT_WINS', 'REJECTED', 'CANCELLED'].includes(
    dispute.status,
  );

  const send = async () => {
    if (sending || !message.trim()) return;
    setSending(true);
    setSendError(null);
    try {
      await request(`/disputes/${id}/messages`, {
        method: 'POST',
        idempotencyKey: key,
        body: { body: message.trim() },
      });
      setMessage('');
      reset();
      query.reload();
    } catch (err) {
      setSendError(err instanceof ApiError ? err.message : 'Could not send. Try again.');
    } finally {
      setSending(false);
    }
  };

  const upload = async () => {
    if (!file || uploading) return;
    setUploading(true);
    setUploadNote(null);
    try {
      const fd = new FormData();
      fd.append('file', file);
      await request(`/disputes/${id}/evidence`, {
        method: 'POST',
        idempotencyKey: key,
        formData: fd,
      });
      setFile(null);
      if (fileInput.current) fileInput.current.value = '';
      setUploadNote('Evidence uploaded.');
      query.reload();
    } catch (err) {
      setUploadNote(err instanceof ApiError ? err.message : 'Upload failed. Try again.');
    } finally {
      setUploading(false);
    }
  };

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <Link to="/disputes" className="link">
        ← All disputes
      </Link>
      <h2 style={{ margin: '10px 0 4px' }}>Case {dispute.case_number}</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>
        {dispute.reason.replace(/_/g, ' ')} · opened {new Date(dispute.created_at).toLocaleString()}
      </p>
      <div style={{ marginBottom: 12 }}>{statusPill(dispute.status)}</div>

      {dispute.explanation && (
        <div className="card" style={{ padding: 14, marginBottom: 12 }}>
          <div className="group-label" style={{ marginTop: 0 }}>Your explanation</div>
          <p className="muted" style={{ margin: 0, fontSize: '.85rem' }}>{dispute.explanation}</p>
        </div>
      )}

      <div className="group-label">Messages</div>
      {dispute.messages.length === 0 ? (
        <p className="empty-note">No messages yet.</p>
      ) : (
        dispute.messages.map((m) => (
          <div key={m.id} className="card" style={{ padding: 12, marginBottom: 8 }}>
            <div className="faint" style={{ fontSize: '.72rem' }}>
              {m.author === 'user' ? 'You' : 'AnbarrPay'} · {new Date(m.created_at).toLocaleString()}
            </div>
            <p style={{ margin: '4px 0 0', fontSize: '.85rem' }}>{m.body}</p>
          </div>
        ))
      )}

      {open && (
        <>
          <label style={{ marginTop: 12 }}>
            Add a message
            <textarea
              value={message}
              onChange={(e) => setMessage(e.target.value)}
              rows={3}
              maxLength={1000}
              style={{ font: 'inherit', padding: '.6rem .75rem', borderRadius: 'var(--radius-m)', border: '1px solid var(--color-border)', width: '100%' }}
            />
          </label>
          {sendError && (
            <p className="form-error" role="alert">
              {sendError}
            </p>
          )}
          <button
            type="button"
            className="button"
            style={{ width: '100%' }}
            disabled={!message.trim() || sending}
            onClick={() => void send()}
          >
            {sending ? 'Sending…' : 'Send message'}
          </button>

          <div className="group-label" style={{ marginTop: 16 }}>Evidence</div>
          <label>
            Attach a file (image or PDF)
            <input
              ref={fileInput}
              type="file"
              accept="image/*,application/pdf"
              onChange={(e) => setFile(e.target.files?.[0] ?? null)}
            />
          </label>
          {uploadNote && (
            <p className="muted" role="status" style={{ fontSize: '.8rem' }}>
              {uploadNote}
            </p>
          )}
          <button
            type="button"
            className="button button-ghost"
            style={{ width: '100%', marginTop: 8 }}
            disabled={!file || uploading}
            onClick={() => void upload()}
          >
            {uploading ? 'Uploading…' : 'Upload evidence'}
          </button>
        </>
      )}
    </div>
  );
}

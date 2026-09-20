import { useRef, useState } from 'react';
import { ApiError } from '../api/client';
import type { KycStatus } from '../api/types';
import { request } from '../api/requests';
import { ScreenState } from '../components/ScreenState';
import { useApiQuery } from '../hooks/useApiQuery';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';

const ID_TYPES = [
  { value: 'national_id', label: 'National ID (NIN)' },
  { value: 'passport', label: 'Passport' },
  { value: 'drivers_license', label: "Driver's license" },
];

const STATUS_COPY: Record<string, { title: string; body: string }> = {
  unverified: {
    title: 'Verify your identity',
    body: 'Submit an ID type and number, then upload the document. Verification unlocks full wallet limits.',
  },
  pending: {
    title: 'Verification in progress',
    body: 'We received your details and are verifying them. You will be notified when this completes — usually within a day.',
  },
  verified: {
    title: 'Identity verified',
    body: 'Your account is fully verified. No further action is needed.',
  },
  rejected: {
    title: 'Verification needs attention',
    body: 'Your submission could not be verified. Update your details below and try again.',
  },
};

/**
 * KYC status + submission (docs/ux-flows.md §1 /kyc, docs/api.md §2). The ID
 * number is sent once over HTTPS and only its masked form ever comes back —
 * the client never displays the raw value.
 */
export function Kyc() {
  const online = useOnline();
  const query = useApiQuery<KycStatus>(online ? '/kyc' : null);
  const { key, reset } = useIdempotentKey();

  const [idType, setIdType] = useState(ID_TYPES[0].value);
  const [idNumber, setIdNumber] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [file, setFile] = useState<File | null>(null);
  const [uploading, setUploading] = useState(false);
  const [uploadMessage, setUploadMessage] = useState<string | null>(null);
  const fileInput = useRef<HTMLInputElement>(null);

  if (!online) return <ScreenState kind="offline" onRetry={query.reload} />;
  if (query.state.kind === 'loading') return <ScreenState kind="loading" />;
  if (query.state.kind === 'error') {
    return <ScreenState kind="error" message={query.state.message} onRetry={query.reload} />;
  }

  const kyc = query.state.data;
  const copy = STATUS_COPY[kyc.status] ?? STATUS_COPY.unverified;
  const editable = kyc.status === 'unverified' || kyc.status === 'rejected';

  const submitId = async () => {
    if (submitting) return;
    setSubmitting(true);
    setError(null);
    try {
      await request<KycStatus>('/kyc', {
        method: 'PUT',
        idempotencyKey: key,
        body: { id_type: idType, id_number: idNumber.trim() },
      });
      setIdNumber('');
      reset();
      query.reload();
    } catch (err) {
      setError(
        err instanceof ApiError ? err.message : 'Could not submit your details. Try again.',
      );
    } finally {
      setSubmitting(false);
    }
  };

  const upload = async () => {
    if (!file || uploading) return;
    setUploading(true);
    setUploadMessage(null);
    try {
      const fd = new FormData();
      fd.append('file', file);
      fd.append('kind', 'id_document');
      await request('/kyc/documents', {
        method: 'POST',
        idempotencyKey: key,
        formData: fd,
      });
      setFile(null);
      if (fileInput.current) fileInput.current.value = '';
      setUploadMessage('Document uploaded.');
      query.reload();
    } catch (err) {
      setUploadMessage(
        err instanceof ApiError ? err.message : 'Upload failed. Try again.',
      );
    } finally {
      setUploading(false);
    }
  };

  return (
    <div className="px" style={{ paddingTop: 16, paddingBottom: 24 }}>
      <h2 style={{ margin: '0 0 4px' }}>{copy.title}</h2>
      <p className="muted" style={{ fontSize: '.85rem' }}>{copy.body}</p>

      <div style={{ display: 'flex', justifyContent: 'center', margin: '12px 0' }}>
        <span
          className={`pill ${
            kyc.status === 'verified'
              ? 'pill-completed'
              : kyc.status === 'rejected'
                ? 'pill-failed'
                : 'pill-pending'
          }`}
        >
          {kyc.status.toUpperCase()}
        </span>
      </div>

      {kyc.id_number_masked && (
        <p className="faint" style={{ fontSize: '.75rem' }}>
          On file: ID ending {kyc.id_number_masked}
        </p>
      )}
      {kyc.rejection_reason && kyc.status === 'rejected' && (
        <div className="card" style={{ padding: 14, marginBottom: 8 }}>
          <p className="muted" style={{ margin: 0, fontSize: '.85rem' }}>
            Reason: {kyc.rejection_reason}
          </p>
        </div>
      )}

      {editable ? (
        <div className="card" style={{ padding: 14 }}>
          <label style={{ marginBottom: 12 }}>
            ID type
            <select value={idType} onChange={(e) => setIdType(e.target.value)}>
              {ID_TYPES.map((t) => (
                <option key={t.value} value={t.value}>
                  {t.label}
                </option>
              ))}
            </select>
          </label>
          <label style={{ marginBottom: 12 }}>
            ID number
            <input
              value={idNumber}
              onChange={(e) => setIdNumber(e.target.value.trim())}
              maxLength={40}
              autoComplete="off"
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
            disabled={idNumber.trim().length < 4 || submitting}
            onClick={() => void submitId()}
          >
            {submitting ? 'Submitting…' : 'Submit for verification'}
          </button>
          <p className="faint" style={{ fontSize: '.72rem', marginTop: 8 }}>
            Your ID number is transmitted once over an encrypted connection and stored masked. It
            is never shown in full again.
          </p>
        </div>
      ) : (
        kyc.status === 'unverified' && null
      )}

      <div className="group-label" style={{ marginTop: 16 }}>Documents</div>
      {kyc.documents.length === 0 ? (
        <p className="empty-note">No documents uploaded yet.</p>
      ) : (
        kyc.documents.map((d) => (
          <div key={d.id} className="set-row">
            <div className="left">
              <span className="ic" aria-hidden>
                📄
              </span>
              <div>
                <div className="lbl">{d.kind.replace(/_/g, ' ')}</div>
                <div className="sub">Uploaded {new Date(d.uploaded_at).toLocaleString()}</div>
              </div>
            </div>
            <span
              className={`pill ${
                d.status === 'approved'
                  ? 'pill-completed'
                  : d.status === 'rejected'
                    ? 'pill-failed'
                    : 'pill-pending'
              }`}
            >
              {d.status}
            </span>
          </div>
        ))
      )}

      <div className="card" style={{ padding: 14, marginTop: 8 }}>
        <label>
          Upload ID document (image or PDF)
          <input
            ref={fileInput}
            type="file"
            accept="image/*,application/pdf"
            onChange={(e) => setFile(e.target.files?.[0] ?? null)}
          />
        </label>
        {uploadMessage && (
          <p className={uploadMessage.includes('uploaded') ? 'muted' : 'form-error'} role="status">
            {uploadMessage}
          </p>
        )}
        <button
          type="button"
          className="button"
          style={{ width: '100%', marginTop: 10 }}
          disabled={!file || uploading}
          onClick={() => void upload()}
        >
          {uploading ? 'Uploading…' : 'Upload document'}
        </button>
      </div>
    </div>
  );
}

import { useState } from 'react';
import { ApiError } from '../api/client';
import { verifyPin } from '../api/pin';
import { Keypad, PinDots } from '../components/Keypad';

/**
 * Shared PIN authorization panel for public pay surfaces (checkout confirm,
 * payment-link pay). Verifies the PIN first (POST /auth/pin/verify →
 * pin_token, docs/api.md §1) and hands the token to the caller's submit —
 * the pay endpoints themselves require the Pin-Token header.
 */
export function PayAuthPanel({
  onSubmit,
  submitting,
  error,
  submitLabel,
}: {
  /** Called with a fresh pin_token once 4 digits are entered. */
  onSubmit: (pinToken: string) => Promise<void>;
  submitting: boolean;
  error: string | null;
  submitLabel: string;
}) {
  const [pin, setPin] = useState('');
  const [verifying, setVerifying] = useState(false);
  const [localError, setLocalError] = useState<string | null>(null);

  const authorize = async () => {
    if (verifying || submitting) return;
    setVerifying(true);
    setLocalError(null);
    try {
      const token = await verifyPin(pin);
      setPin('');
      await onSubmit(token);
    } catch (err) {
      setLocalError(
        err instanceof ApiError ? err.message : 'Authorization failed. Try again.',
      );
    } finally {
      setVerifying(false);
    }
  };

  const busy = verifying || submitting;
  return (
    <>
      <PinDots filled={pin.length} />
      <div style={{ maxWidth: 220, margin: '0 auto' }}>
        <Keypad
          compact
          onDigit={(d) => setPin((p) => (p.length < 4 ? p + d : p))}
          onBackspace={() => setPin((p) => p.slice(0, -1))}
        />
      </div>
      {(localError ?? error) && (
        <p className="form-error" role="alert">
          {localError ?? error}
        </p>
      )}
      <button
        type="button"
        className="button"
        style={{ width: '100%' }}
        disabled={pin.length < 4 || busy}
        onClick={() => void authorize()}
      >
        {busy ? 'Authorizing…' : submitLabel}
      </button>
    </>
  );
}

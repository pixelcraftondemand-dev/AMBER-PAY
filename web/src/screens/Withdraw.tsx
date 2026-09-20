import { useCallback, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { ApiError } from '../api/client';
import type { Beneficiary, Currency, WithdrawalRequest, WithdrawalResponse } from '../api/types';
import { request } from '../api/requests';
import { verifyPin } from '../api/pin';
import { Money, formatMinorUnits } from '../components/Money';
import { Keypad, PinDots } from '../components/Keypad';
import { ScreenState } from '../components/ScreenState';
import { useIdempotentKey } from '../hooks/useIdempotentKey';
import { useOnline } from '../hooks/useOnline';
import { useApiQuery } from '../hooks/useApiQuery';

type Step =
  | { kind: 'form' }
  | { kind: 'review' }
  | { kind: 'submitting' }
  | { kind: 'pending'; amountMinor: number; phone: string }
  | { kind: 'error'; message: string }
  | { kind: 'result'; result: WithdrawalResponse; amountMinor: number; currency: Currency };

const MAX_AMOUNT_MINOR = 99_999_999_999;

/**
 * Withdraw (docs/ux-flows.md §3.3, docs/api.md §14). Destination choice is
 * restricted to VERIFIED beneficiaries — the server enforces it
 * (`destination_not_verified`); the client mirrors it by listing only
 * `active` mobile-money beneficiaries. Funds are held at creation; the ledger
 * debit happens at rail confirmation. An unknown outcome is pending, never
 * failed — reconciliation resolves it.
 */
export function Withdraw() {
  const navigate = useNavigate();
  const online = useOnline();
  const { key, reset } = useIdempotentKey();

  // Beneficiaries load even while the flow is mid-flight: the destination
  // list must reflect the server, not a cached copy.
  const beneficiaryQuery = useApiQuery<Beneficiary[]>(online ? '/beneficiaries' : null);
  const verified =
    beneficiaryQuery.state.kind === 'ready'
      ? beneficiaryQuery.state.data.filter(
          (b: Beneficiary) => b.kind === 'mobile_money' && b.status === 'active',
        )
      : [];

  const [step, setStep] = useState<Step>({ kind: 'form' });
  const [phone, setPhone] = useState('');
  const [currency, setCurrency] = useState<Currency>('SLE');
  const [amountMinor, setAmountMinor] = useState(0);
  const [pin, setPin] = useState('');
  const [pinToken, setPinToken] = useState<string | null>(null);
  const [fieldError, setFieldError] = useState<string | null>(null);

  const load = useCallback(() => beneficiaryQuery.reload(), [beneficiaryQuery]);

  if (!online) {
    return <ScreenState kind="offline" />;
  }

  const submit = async () => {
    if (step.kind === 'submitting') return;
    setStep({ kind: 'submitting' });
    try {
      const token = pinToken ?? (await verifyPin(pin));
      setPinToken(token);
      setPin('');
      const body: WithdrawalRequest = {
        destination_phone: phone.trim(),
        amount_minor: amountMinor,
        currency,
      };
      const result = await request<WithdrawalResponse>('/withdrawals', {
        method: 'POST',
        idempotencyKey: key,
        pinToken: token,
        body,
      });
      setStep({ kind: 'result', result, amountMinor, currency });
    } catch (err) {
      if (err instanceof ApiError && err.status === 0) {
        // Unknown outcome — funds are held server-side; stay pending.
        setStep({ kind: 'pending', amountMinor, phone: phone.trim() });
        return;
      }
      setStep({
        kind: 'error',
        message: err instanceof ApiError ? err.message : 'Withdrawal could not be completed.',
      });
    }
  };

  if (step.kind === 'form') {
    if (beneficiaryQuery.state.kind === 'loading') {
      return <ScreenState kind="loading" />;
    }
    if (beneficiaryQuery.state.kind === 'error') {
      return (
        <ScreenState
          kind="error"
          message={beneficiaryQuery.state.message}
          onRetry={load}
        />
      );
    }
    const phoneKnown = verified.some((b) => b.identifier === phone.trim());
    return (
      <div className="px" style={{ paddingTop: 16, flex: 1, display: 'flex', flexDirection: 'column' }}>
        <h2 style={{ margin: '0 0 4px' }}>Withdraw</h2>
        <div className="faint" style={{ fontSize: '.8rem', marginBottom: 12 }}>
          To a verified mobile-money number
        </div>
        {verified.length === 0 ? (
          <div className="card" style={{ padding: 14 }}>
            <p className="muted" style={{ margin: '0 0 8px', fontSize: '.85rem' }}>
              You have no verified withdrawal destinations yet. Add one first — new destinations
              need verification before they can receive money.
            </p>
            <button
              type="button"
              className="button"
              onClick={() => navigate('/beneficiaries')}
            >
              Add a destination
            </button>
          </div>
        ) : (
          <>
            <div className="group-label">Destination</div>
            {verified.map((b: Beneficiary) => (
              <button
                key={b.id}
                type="button"
                className="set-row"
                style={{ width: '100%', textAlign: 'left', cursor: 'pointer' }}
                aria-pressed={phone === b.identifier}
                onClick={() => {
                  setPhone(b.identifier);
                  setFieldError(null);
                }}
              >
                <div className="left">
                  <span className="ic" aria-hidden>
                    {b.label?.slice(0, 1).toUpperCase() ?? b.identifier.slice(1, 3)}
                  </span>
                  <div>
                    <div className="lbl">{b.label ?? b.identifier}</div>
                    <div className="sub">{b.identifier}</div>
                  </div>
                </div>
                {phone === b.identifier && <span className="pill pill-completed">Selected</span>}
              </button>
            ))}
            <label style={{ marginTop: 4 }}>
              Currency
              <select value={currency} onChange={(e) => setCurrency(e.target.value as Currency)}>
                <option value="SLE">SLE — Sierra Leone</option>
                <option value="USD">USD</option>
              </select>
            </label>
            <div style={{ margin: '12px 0 0' }}>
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
            {fieldError && (
              <p className="form-error" role="alert">
                {fieldError}
              </p>
            )}
            <div style={{ marginTop: 'auto', paddingBottom: 16, paddingTop: 12 }}>
              <button
                type="button"
                className="button"
                style={{ width: '100%' }}
                disabled={!phoneKnown || amountMinor <= 0}
                onClick={() => {
                  if (!phoneKnown) {
                    setFieldError('Choose a verified destination.');
                    return;
                  }
                  setFieldError(null);
                  setStep({ kind: 'review' });
                }}
              >
                Continue
              </button>
            </div>
          </>
        )}
      </div>
    );
  }

  if (step.kind === 'review' || step.kind === 'submitting') {
    const submitting = step.kind === 'submitting';
    return (
      <div className="px" style={{ paddingTop: 16, flex: 1, display: 'flex', flexDirection: 'column' }}>
        <button
          type="button"
          className="link"
          onClick={() => !submitting && setStep({ kind: 'form' })}
        >
          ← Back
        </button>
        <h2 style={{ margin: '14px 0 10px' }}>Review withdrawal</h2>
        <div className="card-flat" style={{ padding: '4px 14px' }}>
          <div className="review-row">
            <span className="rv-label muted">To number</span>
            <span className="rv-value">{phone}</span>
          </div>
          <div className="review-row">
            <span className="rv-label muted">Amount</span>
            <span className="rv-value">
              <Money minor={amountMinor} currency={currency} />
            </span>
          </div>
          <div className="review-row">
            <span className="rv-label muted">Fee</span>
            <span className="rv-value muted">Confirmed by AnbarrPay at authorization</span>
          </div>
        </div>
        <p className="faint" style={{ fontSize: '.75rem', marginTop: 12, lineHeight: 1.5 }}>
          Funds are held from your balance immediately and leave it when the mobile-money provider
          confirms the payout. Changing the destination afterwards requires re-authorization.
        </p>
        <PinDots filled={pin.length} />
        <div style={{ maxWidth: 220, margin: '0 auto' }}>
          <Keypad
            compact
            onDigit={(d) => setPin((p) => (p.length < 4 ? p + d : p))}
            onBackspace={() => setPin((p) => p.slice(0, -1))}
          />
        </div>
        <div style={{ marginTop: 'auto', paddingBottom: 16, paddingTop: 12 }}>
          <button
            type="button"
            className="button"
            style={{ width: '100%' }}
            disabled={pin.length < 4 || submitting}
            onClick={() => void submit()}
          >
            {submitting ? 'Sending…' : 'Confirm withdrawal'}
          </button>
        </div>
      </div>
    );
  }

  if (step.kind === 'pending') {
    return (
      <div className="pending-state" style={{ flex: 1 }}>
        <div className="ring">
          <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="var(--gold-800)" strokeWidth="2">
            <circle cx="12" cy="12" r="9" />
            <path d="M12 7v5l3 3" />
          </svg>
        </div>
        <h2 style={{ margin: 0 }}>Withdrawal pending</h2>
        <p className="muted" style={{ fontSize: '.85rem', margin: 0 }}>
          {formatMinorUnits(step.amountMinor, currency)} to {step.phone} hasn't confirmed yet — the
          connection dropped before the provider responded. The funds are held and it has not
          failed.
        </p>
        <span className="pill pill-pending pill-sm">PENDING</span>
        <button
          type="button"
          className="button button-ghost"
          style={{ marginTop: 14, width: '100%' }}
          onClick={() => void submit()}
        >
          Check status again
        </button>
      </div>
    );
  }

  if (step.kind === 'error') {
    return (
      <div className="pending-state" style={{ flex: 1 }}>
        <div className="ring ring-danger">
          <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="var(--red-700)" strokeWidth="2" strokeLinecap="round">
            <path d="M6 6l12 12M18 6L6 18" />
          </svg>
        </div>
        <h2 style={{ margin: 0 }}>Withdrawal couldn't be completed</h2>
        <p className="muted" style={{ fontSize: '.85rem', margin: 0 }}>{step.message}</p>
        <button
          type="button"
          className="button"
          style={{ marginTop: 14, width: '100%' }}
          onClick={() => {
            reset();
            setAmountMinor(0);
            setPin('');
            setPinToken(null);
            setStep({ kind: 'form' });
          }}
        >
          Try again
        </button>
      </div>
    );
  }

  const { result } = step;
  const completed = result.status === 'COMPLETED';
  return (
    <div className="pending-state" style={{ flex: 1 }}>
      <div className="ring">
        {completed ? (
          <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="var(--green-700)" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M5 12l5 5 9-11" />
          </svg>
        ) : (
          <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="var(--gold-800)" strokeWidth="2">
            <circle cx="12" cy="12" r="9" />
            <path d="M12 7v5l3 3" />
          </svg>
        )}
      </div>
      <h2 style={{ margin: 0 }}>
        {completed ? 'Withdrawal confirmed' : "We're confirming your withdrawal"}
      </h2>
      <p className="muted" style={{ fontSize: '.85rem', margin: 0 }}>
        {formatMinorUnits(step.amountMinor, step.currency)} to {phone}
      </p>
      <span className={`pill ${completed ? 'pill-completed' : 'pill-pending'} pill-sm`}>
        {result.status}
      </span>
      <p className="faint" style={{ fontSize: '.72rem', margin: 0 }}>
        Reference {result.id}
        {result.rail_reference ? ` · rail ref ${result.rail_reference}` : ''}
      </p>
      <button
        type="button"
        className="button button-ghost"
        style={{ marginTop: 14, width: '100%' }}
        onClick={() => {
          reset();
          setPhone('');
          setAmountMinor(0);
          setPin('');
          setPinToken(null);
          setStep({ kind: 'form' });
        }}
      >
        Done
      </button>
    </div>
  );
}

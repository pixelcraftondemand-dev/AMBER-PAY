# AMBER PAY — API Surface Proposal

- **External API**: REST over HTTPS, JSON, versioned `/v1` (e.g. `https://api.amberpay.sl/v1`).
- **Auth**: `Authorization: Bearer <access_token>` (user/session). `X-API-Key` is a target merchant-server contract and is not implemented by the current Rust Core API. PIN verification issues a short-lived (2-minute) `pin_token` for money-moving endpoints.
- **Idempotency**: money-moving `POST` requests require an `Idempotency-Key`; same-key/same-request replays the original response, while same-key/different-request returns `409`. Check the runtime inventory below for route-specific implementation gaps.
- **Errors**: RFC 7807-style problem+json: `{ "error": { "code", "message", "field?", "request_id" } }`. HTTP codes: 400 validation, 401 auth, 403 forbidden, 404, 409 conflict/idempotency mismatch, 422 insufficient funds/hold expiry, 429 rate limited (`Retry-After`).
- **Amounts**: always minor units (integer cents) — `"amount_minor": 1500` means SLE 15.00.
- **Pagination**: cursor-based (`?cursor=&limit=`, default 25, max 100) for list endpoints.
- **Internal**: Java↔Rust uses gRPC (`docs/architecture.md` §8). Rails callbacks arrive on public endpoints below.

---

## Current Rust Core API implementation

This inventory describes routes currently mounted by `core-api/src/lib.rs`.
The API tables below are the target surface; a route appearing there does not
mean it is implemented or safe to wire into the website. Protected routes
require `Authorization: Bearer <access_token>` unless stated otherwise.

| Method | Path | Current request and response | Status |
|---|---|---|---|
| POST | `/v1/auth/otp/request` | `{email, purpose: "sign_in"}` → `{sent, expires_in, dev_code?}`. Email is trimmed and case-folded; `dev_code` is debug-build-only. Release builds deliver with Resend and require `RESEND_API_KEY` + `RESEND_FROM_EMAIL` and a verified sender domain. | Implemented; provider config required |
| POST | `/v1/auth/otp/verify` | `{email, purpose: "sign_in", code, display_name?}` → `{access_token, refresh_token, expires_in}`. New sign-ins create email-only users; legacy phone-only users are not auto-linked. | Implemented |
| POST | `/v1/auth/signin` | Same handler and shape as `/v1/auth/otp/verify`. | Implemented alias |
| POST | `/v1/auth/refresh` | `{refresh_token}` → rotated `{access_token, refresh_token, expires_in}`. | Implemented |
| POST | `/v1/auth/logout` | `{refresh_token}` → `{ok: true}`. | Implemented |
| POST | `/v1/auth/pin/set` | Bearer auth; `{pin, current_pin?}` → `{ok: true}`. | Implemented; initial set does not yet require OTP |
| POST | `/v1/auth/pin/verify` | Bearer auth; `{pin}` → `{pin_token, expires_in}`. | Implemented |
| GET | `/v1/merchants` | Bearer auth → the caller's merchant profile. | Implemented |
| POST | `/v1/merchants` | Bearer auth; `{name}` → merchant profile. | Implemented |
| POST | `/v1/merchants/{id}/api-keys` | Bearer auth; `{environment, scopes}` → API key once. Sandbox and production keys are separated. | Implemented |
| POST | `/v1/checkouts` | Sandbox X-API-Key; wallet-funded checkout with merchant idempotency key → hold and checkout URL. | Implemented; wallet only |
| GET | `/v1/checkouts/{id}` | X-API-Key with `checkouts:read` → checkout status. | Implemented |
| POST | `/v1/checkouts/{id}/confirm` | Bearer auth + Pin-Token + Idempotency-Key → capture hold. | Implemented |
| POST | `/v1/checkouts/{id}/cancel` | X-API-Key with `checkouts:write` + Idempotency-Key → release hold. | Implemented |
| POST | `/v1/checkouts/{id}/refund` | X-API-Key with `refunds:write` + Idempotency-Key → partial/full refund. | Implemented |
| GET | `/v1/wallets` | Bearer auth → array of `{id, currency, label, is_primary, status, available_minor, held_minor, total_minor}`. | Implemented |
| POST | `/v1/wallets` | Bearer auth; `{account_id, label?, primary?}` → one wallet object as above. | Implemented, but the account is only checked for existence, not caller ownership; do not enable until ownership is verified |
| GET | `/v1/vault/goals` | Bearer auth → array of goals with `locks` (`hold_id`, `amount_minor`, `locked_at`, `released_at`). | Implemented, but not safe to wire yet |
| POST | `/v1/vault/goals` | Bearer auth; `{name, currency, amount_minor, target_minor?, maturity_at?}` → `{id, status, locked_minor, hold_id}`. | Implemented, but missing PIN step-up and client idempotency |
| POST | `/v1/vault/goals/{id}/locks` | Bearer auth; `{amount_minor}` → `{hold_id, locked_minor}`. | Implemented, but missing PIN step-up and client idempotency |
| POST | `/v1/vault/goals/{id}/release` | Bearer auth; `{hold_id?}` → `{released_minor, released_holds}`. | Implemented, but missing PIN step-up and client idempotency |
| POST | `/v1/transfers` | Bearer auth, `Pin-Token` and `Idempotency-Key`; `{recipient_email_or_phone, amount_minor, currency, note?}` → `{id, status, journal_id: UUID|null, fee_minor, tax_minor, total_minor}`. | Implemented; high-value `Otp-Code` is not enforced |
| POST | `/v1/ai/chat` | Bearer auth; `{message}` → `{message}`. | Implemented |

The current router does **not** mount registration/password login, wallet
detail or statement routes, transfer detail, top-ups, beneficiaries, KYC,
merchant, or disputes endpoints. Website calls to these routes are not
supported yet. The React app also currently has no sign-in/session layer
(`web/src/App.tsx`) and must not be deployed publicly in this state.

Do not enable the vault money-moving routes in the website until PIN step-up
and client idempotency are enforced. The target contract in §6b requires
`Pin-Token`; the current vault handlers do not enforce it.

---

## 1. Auth & Identity

The following is the target API contract; the currently implemented
email-OTP routes and their exact shapes are listed above.

| Method | Path | Description |
|---|---|---|
| POST | `/v1/auth/register` | Planned: registration flow; current OTP sign-in creates a user on first successful verification. |
| POST | `/v1/auth/login` | Planned: email/password login; current sign-in uses email OTP. |
| POST | `/v1/auth/refresh` | `{refresh_token}` → new access and refresh tokens. |
| POST | `/v1/auth/logout` | `{refresh_token}` → revoke that refresh session. |
| POST | `/v1/auth/pin/set` | `{pin, otp}` — set/change PIN (OTP for change) |
| POST | `/v1/auth/pin/verify` | `{pin}` → `{pin_token}` (TTL 2 min) used on confirm endpoints |
| POST | `/v1/auth/otp/request` | `{email, purpose: "sign_in"}` → `{sent, expires_in, dev_code?}`; release delivery uses Resend. |
| POST | `/v1/auth/otp/verify` | `{email, purpose: "sign_in", code, display_name?}` → access and refresh tokens. |
| POST | `/v1/auth/password/reset` | `{email, otp, new_password}` |

## 2. KYC

| Method | Path | Description |
|---|---|---|
| GET | `/v1/kyc` | current KYC status + fields |
| PUT | `/v1/kyc` | `{id_type, id_number}` — re-submit; status → `pending` |
| POST | `/v1/kyc/documents` | multipart upload of ID document → `kyc_documents` row |
| GET | `/v1/kyc/documents` | list documents + status |

## 3. Wallets

| Method | Path | Description |
|---|---|---|
| GET | `/v1/wallets` | Implemented list: `{id, currency, label, is_primary, status, available_minor, held_minor, total_minor}` |
| GET | `/v1/wallets/{id}` | detail incl. status |
| GET | `/v1/wallets/{id}/transactions` | paginated ledger statement (from gRPC `ListEntries`) |
| GET | `/v1/wallets/{id}/holds` | open holds |

## 4. P2P Transfers

| Method | Path | Description |
|---|---|---|
| POST | `/v1/transfers` | `{recipient_email_or_phone, amount_minor, currency, note}` + `Pin-Token` and `Idempotency-Key`. Recipients may be a verified email, legacy verified E.164 phone, or account UUID; email handles are case-insensitive. High-value `Otp-Code` is planned but not enforced. |
| GET | `/v1/transfers/{id}` | Planned: status + journal reference. |

## 5. Merchant Checkout

Merchant authenticates with `X-API-Key`; buyer is the customer.

| Method | Path | Description |
|---|---|---|
| POST | `/v1/checkouts` | merchant side: `{amount_minor, currency, payment_method, buyer:{email, phone}, payment_code, return_url, metadata}` → `{id, status, checkout_url}` |
| GET | `/v1/checkouts/{id}` | status poll (merchant or buyer) |
| POST | `/v1/checkouts/{id}/confirm` | buyer: `{pin_token}` — confirms wallet-funded checkout (captures hold) |
| POST | `/v1/checkouts/{id}/pay-card` | buyer: `{payment_method_id}` → 3DS redirect URL |
| POST | `/v1/checkouts/{id}/pay-mobile-money` | buyer: `{rail, phone}` → rail flow |
| POST | `/v1/checkouts/{id}/cancel` | merchant or buyer; releases hold if held |
| POST | `/v1/checkouts/{id}/refund` | merchant: full/partial refund → reversal journal |

## 6. Mobile Money Top-ups & Bills

| Method | Path | Description |
|---|---|---|
| POST | `/v1/topups` | user: `{rail, destination_phone, amount_minor, currency}` — wallet-funded; `Pin-Token` + OTP if high value |
| GET | `/v1/topups/{id}` | status incl. `rail_reference` |
| POST | `/v1/bills` | (future) bill payments — same shape as topups with `bill_provider` |

## 6b. Vault (goal savings over ledger holds — see docs/vault.md)

| Method | Path | Description |
|---|---|---|
| GET | `/v1/vault/goals` | list goals incl. open locks (hold ids, amounts, expiry) |
| POST | `/v1/vault/goals` | create + first lock: `{name, currency, amount_minor, target_minor?, maturity_at?}` + `Pin-Token` → 201 |
| POST | `/v1/vault/goals/{id}/locks` | add a lock: `{amount_minor}` + `Pin-Token` |
| POST | `/v1/vault/goals/{id}/release` | unlock: `{hold_id?}` (omit = all open holds) + `Pin-Token` |

Each lock maps 1:1 to a ledger `HoldFunds`; release maps to `ReleaseHold`
(whole-hold, no partial unlock). KYC tier gates goal count and caps.

## 6c. Beneficiaries

| Method | Path | Description |
|---|---|---|
| GET | `/v1/beneficiaries` | saved recipients `{id, name, email_or_phone}` — feeds the Send flow's picker |
| POST | `/v1/beneficiaries` | (future) add manually — sensitive action: strong auth + cooling-off (§18) |
| PUT | `/v1/beneficiaries/{id}` | (future) edit |
| DELETE | `/v1/beneficiaries/{id}` | (future) remove |

The server derives recipients from paid transfers; the client never infers
them from statement rows (statements carry no counterparty identity by
design).

## 7. Agent Cash-in / Cash-out

| Method | Path | Description |
|---|---|---|
| POST | `/v1/agents/cash-in` | agent: `{user_phone, amount_minor, currency}` → customer wallet credited; agent float debited; commission credited |
| POST | `/v1/agents/cash-out` | agent: `{user_phone, amount_minor, currency}` → customer wallet debited; agent float credited |
| GET | `/v1/agents/float` | float balance + today's volume |
| GET | `/v1/agents/transactions` | paginated movement history |

## 8. Cards (after PSP selection)

| Method | Path | Description |
|---|---|---|
| POST | `/v1/payment-methods/cards` | `{psp_token}` → save card for buyer |
| GET | `/v1/payment-methods` | saved cards |
| POST | `/v1/payment-methods/cards/{id}/3ds-challenge` | complete 3DS challenge (redirect back from PSP) |

## 9. Inbound rail callbacks (from rails/PSP)

| Method | Path | Description |
|---|---|---|
| POST | `/v1/rails/{rail}/callbacks` | Orange Money / Afrimoney / PSP / bank notifications. Treated as acceleration signals; reconciliation is source of truth. Authenticated per rail. |
| GET | `/v1/rails/{rail}/status` | ops health check per rail adapter |

## 10. Admin / Ops (role-gated)

| Method | Path | Description |
|---|---|---|
| GET | `/v1/admin/users` | search users |
| POST | `/v1/admin/users/{id}/suspend` | suspend/close |
| GET | `/v1/admin/transactions` | search journals (via ledger read) |
| POST | `/v1/admin/adjustments` | manual correction journal (requires two approvers) |
| GET | `/v1/admin/reconciliations` | run history |
| POST | `/v1/admin/reconciliations/run` | `{rail, period}` — trigger on-demand run |
| GET | `/v1/admin/fraud` | rule hits, velocity breaches |
| PUT | `/v1/admin/velocity-limits` | update limits config |

---

## 11. Outbound Webhook Events (to merchants)

Delivered to `merchants.webhook_url`, signed `X-Amber-Signature: sha256=HMAC(webhook_secret, raw_body)`, retried with exponential backoff + jitter (e.g. 1m → 2m → 4m … max 10 attempts, then dead-letter).

| Event | Trigger |
|---|---|
| `checkout.created` | checkout created |
| `checkout.succeeded` | funds captured to merchant wallet |
| `checkout.failed` | payment failed / declined |
| `checkout.expired` | hold expired / checkout abandoned |
| `checkout.refunded` | refund posted |
| `transfer.completed` | P2P settled |
| `topup.completed` | mobile money top-up confirmed by rail |
| `agent.cashin.completed` / `agent.cashout.completed` | cash movement posted |

Payload shape (consistent across events):

```json
{
  "id": "evt_...",
  "type": "checkout.succeeded",
  "created_at": "2026-09-04T10:00:00Z",
  "data": {
    "checkout_id": "...",
    "journal_id": "...",
    "amount_minor": 1500,
    "currency": "SLE",
    "payment_method": "wallet",
    "payment_code": "...",
    "metadata": {}
  }
}
```

---

## 12. Internal gRPC — Ledger Service

Full proto definition will be written in step 1 of the build; the interface (from `docs/architecture.md` §8):

```
HoldFunds / CaptureHold / ReleaseHold   — holds lifecycle
PostTransfer / PostFee                  — journal posting (P2P, topups, cash movements, standalone fees)
GetAccount / ListEntries                — balances & statements
AuditAccounts                           — internal recompute job
```

Every request carries `idempotency_scope`, `idempotency_key`, and origin metadata (`origin_user_id`, `origin_channel`, `origin_session_id`, `payment_code`) so the ledger itself records full traceability.
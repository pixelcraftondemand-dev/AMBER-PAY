# ANBARR PAY — API Surface Proposal

- **External API**: REST over HTTPS, JSON, versioned `/v1` (e.g. `https://api.anbarrpay.sl/v1`).
- **Auth**: `Authorization: Bearer <access_token>` (user/session) or `X-API-Key` (merchant server-to-server). PIN verification issues a short-lived (e.g. 2-minute) `pin_token` used on transaction-confirm endpoints.
- **Idempotency**: every `POST` accepts `Idempotency-Key` header; duplicates replay the original response (204/200 with cached body).
- **Errors**: RFC 7807-style problem+json: `{ "error": { "code", "message", "field?", "request_id" } }`. HTTP codes: 400 validation, 401 auth, 403 forbidden, 404, 409 conflict/idempotency mismatch, 422 insufficient funds/hold expiry, 429 rate limited (`Retry-After`).
- **Amounts**: always minor units (integer cents) — `"amount_minor": 1500` means SLE 15.00.
- **Pagination**: cursor-based (`?cursor=&limit=`, default 25, max 100) for list endpoints.
- **Internal**: Java↔Rust uses gRPC (`docs/architecture.md` §8). Rails callbacks arrive on public endpoints below.

---

## 1. Auth & Identity

| Method | Path | Description |
|---|---|---|
| POST | `/v1/auth/register` | `{email, phone, full_name, password, kyc:{id_type, id_number}}` → creates user + SLE wallet (+ USD wallet). 201. |
| POST | `/v1/auth/login` | `{email, password}` → `{access_token, refresh_token}` |
| POST | `/v1/auth/refresh` | `{refresh_token}` → new access token |
| POST | `/v1/auth/logout` | revoke refresh token |
| POST | `/v1/auth/pin/set` | `{pin, otp}` — set/change PIN (OTP for change) |
| POST | `/v1/auth/pin/verify` | `{pin}` → `{pin_token}` (TTL 2 min) used on confirm endpoints |
| POST | `/v1/auth/otp/request` | `{purpose}` → sends OTP (SMS, email fallback) |
| POST | `/v1/auth/otp/verify` | `{purpose, code}` → ok |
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
| GET | `/v1/wallets` | list: `{id, currency, available_minor, held_minor, total_minor}` |
| GET | `/v1/wallets/{id}` | detail incl. status |
| GET | `/v1/wallets/{id}/transactions` | paginated ledger statement (from gRPC `ListEntries`) |
| GET | `/v1/wallets/{id}/holds` | open holds |

## 4. P2P Transfers

| Method | Path | Description |
|---|---|---|
| POST | `/v1/transfers` | `{recipient_email_or_phone, amount_minor, currency, note}` + `Pin-Token` header. High value (> threshold) requires `Otp-Code` too. |
| GET | `/v1/transfers/{id}` | status + journal reference |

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

Delivered to `merchants.webhook_url`, signed `X-Anbarr-Signature: sha256=HMAC(webhook_secret, raw_body)`, retried with exponential backoff + jitter (e.g. 1m → 2m → 4m … max 10 attempts, then dead-letter).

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

---

## 13. Beneficiaries

A beneficiary is a saved, verified payee for withdrawals and quick sends.
Sensitive actions: creation/change require PIN (or step-up), trigger risk
evaluation and — where configured — a cooling-off window before first use
(docs/ux-flows.md §3.4).

| Method | Path | Description |
|---|---|---|
| GET | `/v1/beneficiaries` | list saved beneficiaries |
| POST | `/v1/beneficiaries` | `{kind: 'anbarrpay'\|'mobile_money', identifier, label?}` + `Pin-Token`; 201 with `status: 'pending'` until verified |
| PUT | `/v1/beneficiaries/{id}` | `{label?}` — rename only; identifier changes create a new beneficiary |
| DELETE | `/v1/beneficiaries/{id}` | remove |

Beneficiary shape: `{id, kind, identifier, label?, status, created_at, cooling_off_until?}`. `status`: `pending` (verification/cooling-off) · `active` · `blocked` (risk) — blocked reasons are never detailed to the client.

## 14. Withdrawals

Funds are **held** at creation; the ledger debit posts when the rail confirms;
a failed payout releases the hold (docs/ux-flows.md §3.3). Destinations are
verified mobile-money numbers only — unverified destinations are rejected with
`destination_not_verified`.

| Method | Path | Description |
|---|---|---|
| POST | `/v1/withdrawals` | `{destination_phone, amount_minor, currency}` + `Pin-Token` (+ `Otp-Code` for high value); 202 `{id, status: 'PENDING', hold_id?}` |
| GET | `/v1/withdrawals/{id}` | status incl. `rail_reference` once the rail acks |

## 15. Payment links & QR (public buyer surface)

Payment links are cryptographically unguessable, expire, are revocable,
bound to their merchant, and tamper-proof on amount (docs/ux-flows.md §3.5).
Merchant-side management:

| Method | Path | Description |
|---|---|---|
| POST | `/v1/payment-links` | merchant: `{amount_minor?, currency, description, expires_in_s?, single_use?}` → `{id, url, status}` (amount optional = payer-entered) |
| GET | `/v1/payment-links` | merchant: list with status |
| POST | `/v1/payment-links/{id}/revoke` | merchant: revoke |

Public buyer surface (no auth):

| Method | Path | Description |
|---|---|---|
| GET | `/v1/pay/{linkId}` | resolve: `{merchant_name, amount_minor?, currency, description, status, expires_at}` — 410 `expired` / `revoked`; never leaks other links |
| POST | `/v1/pay/{linkId}/pay` | buyer: `{amount_minor?}` (required when the link is payer-entered) + `Pin-Token` for wallet-funded payment → `{payment_id, status}` |

QR codes encode the same `/pay/{linkId}` URLs; the scanner deep-links to the
resolved page. Amounts render from the server response only.

## 16. Buyer checkout (public/checkout surface)

`POST /v1/checkouts` (§5) creates the checkout; the buyer page polls status and
confirms. Wallet-funded confirm requires `Pin-Token`; OTP for high value.

| Method | Path | Description |
|---|---|---|
| GET | `/v1/checkouts/{id}` | poll (documented §5; buyer-visible fields only: merchant name, amount, currency, fee, total, status, expiry) |
| POST | `/v1/checkouts/{id}/confirm` | buyer: `Pin-Token` header → `{payment_id, status}`; captures the hold |
| POST | `/v1/checkouts/{id}/cancel` | buyer cancel before confirm |

## 17. Disputes

Created from a transaction (§3.6 intake: reason → explanation → evidence).
The original financial record is never modified; funds may be held during the
case.

| Method | Path | Description |
|---|---|---|
| POST | `/v1/disputes` | `{transaction_id, reason, explanation?, evidence_ids?}` + `Idempotency-Key`; 201 `{id, status: 'OPEN', case_number}` |
| GET | `/v1/disputes` | list own disputes (cursor pagination) |
| GET | `/v1/disputes/{id}` | detail: status, timestamps, messages, evidence |
| POST | `/v1/disputes/{id}/messages` | `{body}` — communication thread |
| POST | `/v1/disputes/{id}/evidence` | multipart file upload → `{evidence_id, status}` |

`status`: `OPEN` · `UNDER_REVIEW` · `WAITING_FOR_USER` · `RESOLVED_CUSTOMER_WINS` · `RESOLVED_MERCHANT_WINS` · `REJECTED` · `CANCELLED`. `reason`: `unauthorized` · `not_received` · `wrong_amount` · `merchant_dispute` · `other` (matches TransactionDetail intake).

## 18. Account security (freeze, devices, sessions)

| Method | Path | Description |
|---|---|---|
| POST | `/v1/security/freeze` | `{reason?}` — immediate financial restriction; ledger status checked server-side (docs/ux-flows.md §3.6) |
| POST | `/v1/security/unfreeze` | strong auth: `Pin-Token` + OTP → unfreeze |
| GET | `/v1/security/devices` | device registry: `{id, label, created_at, last_seen_at, current}` |
| DELETE | `/v1/security/devices/{id}` | unbind a device (not the current one) |
| GET | `/v1/security/sessions` | active sessions: `{id, device_id?, created_at, last_seen_at, ip_prefix, current}` |
| DELETE | `/v1/security/sessions/{id}` | revoke one session |
| POST | `/v1/security/sessions/revoke-others` | revoke all other sessions |

## 19. API keys (merchant/business)

Secrets are shown **once**, at creation (docs/ux-flows.md §3.6).

| Method | Path | Description |
|---|---|---|
| GET | `/v1/api-keys` | list: `{id, label, scopes, created_at, last_used_at?, status}` — never the secret |
| POST | `/v1/api-keys` | `{label, scopes[]}` + `Pin-Token`; 201 `{id, label, scopes, secret}` — `secret` only in this response |
| POST | `/v1/api-keys/{id}/rotate` | new secret returned once; old secret valid until `retire_at` |
| DELETE | `/v1/api-keys/{id}` | revoke |

## 20. Business accounts & approval workflow

`Employee creates payment → Pending approval → Manager approves → Payment
executes` (docs/ux-flows.md §3.6). Approver identity is confirmed server-side
by role; the client only renders the queue.

| Method | Path | Description |
|---|---|---|
| GET | `/v1/business/members` | `{members: [{user_id, name, role, status}]}` |
| POST | `/v1/business/members/invite` | `{email, role}` + `Pin-Token` (owner/admin only) |
| PUT | `/v1/business/members/{userId}` | `{role}` (owner only) |
| DELETE | `/v1/business/members/{userId}` | remove member |
| GET | `/v1/business/approvals` | approval queue for the caller's role |
| POST | `/v1/business/approvals/{id}/approve` | approver: `Pin-Token` |
| POST | `/v1/business/approvals/{id}/reject` | approver: `{reason?}` |
| GET | `/v1/business/reports/summary` | period summary for the account |

## 21. Support tickets

| Method | Path | Description |
|---|---|---|
| GET | `/v1/support/tickets` | list own tickets |
| POST | `/v1/support/tickets` | `{subject, body, category?}` + `Idempotency-Key`; 201 |
| GET | `/v1/support/tickets/{id}` | detail with message thread |
| POST | `/v1/support/tickets/{id}/messages` | `{body}` |

## 22. Merchant summary

| Method | Path | Description |
|---|---|---|
| GET | `/v1/merchant/summary` | `{settled_minor, pending_minor, currency, open_checkouts, recent_checkouts: Checkout[]}` — derived from the merchant's own records |
| GET | `/v1/merchant/checkouts` | merchant's checkouts (cursor pagination) |

## 23. Identity

| Method | Path | Description |
|---|---|---|
| GET | `/v1/me` | `{id, email?, phone?, full_name, kyc_status, account_status, frozen}` from the access token's identity claims |

## 24. Money requests (receive money)

| Method | Path | Description |
|---|---|---|
| POST | `/v1/requests` | `{to_email_or_phone, amount_minor, currency, note?}`; 201 `{id, status: 'PENDING'}` |
| GET | `/v1/requests` | incoming + outgoing requests (cursor pagination) |
| POST | `/v1/requests/{id}/fulfill` | payer: pays the request (delegates to the transfer path; same PIN/idempotency rules) |
| POST | `/v1/requests/{id}/decline` | payer declines |
| POST | `/v1/requests/{id}/cancel` | requester cancels |
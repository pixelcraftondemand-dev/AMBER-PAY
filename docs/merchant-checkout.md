# Merchant checkout: integration guide and status

How a marketplace (ABU Marketplace is the first) takes payments through Anbarr Pay, and what is and is not real yet.

## Status

| Piece | State |
|---|---|
| Checkouts stored in Postgres (`app.checkouts`, migration V2) | Done. Restart-safe, multi-instance-safe, idempotent per merchant. |
| Wallet payment (`/confirm`, buyer session + PIN) | Done. Posts a real ledger journal. |
| Mobile-money payment (`/pay-mobile-money`) | Done against the **sandbox** rail, and a **live adapter through Monime** (Orange Money + Afrimoney) is built and tested against a stand-in server. It has not run against Monime itself: that needs your Monime credentials (see *Going live with Monime*). |
| Rail callback → checkout resolution | Done. HMAC-signed callbacks only. Amount and currency are checked before crediting. Monime webhooks are verified with Monime's own signature scheme and de-duplicated in Postgres. |
| KYC limits | Done. Wallet checkouts and transfers are held to the payer's KYC tier limits (placeholder values until Bank of Sierra Leone sets them; `docs/kyc-aml.md`). |
| Refunds | Done in the ledger. A wallet payment goes back to the buyer's wallet. A mobile-money payment goes back to the rail bridge and is then **paid out to the phone that paid** through Monime payouts (`refund_payout` on the checkout reports `processing`, `completed` or `failed`). A failed payout never undoes the refund; retry it with `POST /v1/checkouts/{id}/refund-payouts/retry`. |
| Outbound webhooks | Done. Transactional outbox, HMAC-signed, exponential backoff, dead-letter. |
| Checkout expiry | Done. Unpaid checkouts expire after `checkout-ttl-minutes` and emit `checkout.expired`. |

### Not done, and outside this change

- **Merchant withdrawals to a phone or bank.** Refunds are paid out to the buyer's phone through Monime payouts, but merchants cannot yet withdraw their wallet balance to mobile money or a bank.
- **Payout reconciliation.** Monime payouts (`pyt-…`) are not yet matched by the ledger's statement reconciliation, which knows payment codes only; check refund payouts against the Monime dashboard until it does.
- **Licensing.** Holding customer money in Sierra Leone requires Bank of Sierra Leone authorisation and a partner-bank escrow arrangement (production-readiness audit §K). Code cannot replace this.
- **Wallet records are still in memory.** `LedgerWalletService` keeps its user → ledger-account map in memory. The ledger keeps the balances safe, but a restart loses the mapping until it is persisted (audit C-1).
- **Stuck collections.** A checkout stays `processing` until its rail callback arrives. A reaper that asks the rail for the status of old processing checkouts needs a live rail's status API.
- **Replay cache (sandbox callbacks only).** Sandbox rail callback event ids are de-duplicated in memory per instance; Monime webhook ids are de-duplicated in Postgres (`app.rail_webhook_events`). Crediting stays idempotent regardless: the ledger key is `collect-<checkout id>` and the state change is conditional.

## Flow

```text
Marketplace server                     Anbarr Pay Core API                   Rail (sandbox / live)
──────────────────                     ───────────────────                   ─────────────────────
POST /v1/checkouts  (X-API-Key) ─────▶ created
POST /v1/checkouts/{id}/pay-mobile-money ─▶ processing ── collection request ─▶ USSD prompt on buyer phone
                                                                            buyer approves
                                       ◀── POST /v1/rails/{rail}/callbacks (signed) ──
                                       ledger: rail_bridge → merchant wallet
                                       succeeded  + outbox row (same DB transaction)
◀── POST <merchant webhook>  checkout.succeeded (X-Anbarr-Signature)
```

## Endpoints the marketplace calls

All of these are server to server, with `X-API-Key: <merchant key>`.

| Method | Path | Body | Notes |
|---|---|---|---|
| POST | `/v1/checkouts` | `{amount_minor, currency: SLE\|USD, payment_method, buyer:{email, phone}, payment_code, return_url, metadata}` | Send `Idempotency-Key` (for example the order id). A repeat returns the same checkout. |
| POST | `/v1/checkouts/{id}/pay-mobile-money` | `{rail: "orange-money"\|"afrimoney", phone?}` | Returns `202` with `status: processing` and a `rail_reference`. `phone` defaults to `buyer.phone`. |
| GET | `/v1/checkouts/{id}` | — | Polling fallback. Only the owning merchant or the buyer can read a checkout. |
| POST | `/v1/checkouts/{id}/cancel` | — | Unpaid checkouts only. |
| POST | `/v1/checkouts/{id}/refund` | `{amount_minor?}` | Omit `amount_minor` to refund the remainder. Partial refunds accumulate. A mobile-money refund is paid out to the payer's phone. |
| POST | `/v1/checkouts/{id}/refund-payouts/retry` | — | Owning merchant. Retries refund payouts that failed. One the rail never answered is resent with the same idempotency key, so it cannot be paid twice; one the rail said failed gets a new key. 409 when nothing failed. |

Statuses: `created → processing → succeeded | failed`, `created → cancelled | expired`, `succeeded → partially_refunded → refunded`.

## Webhooks the marketplace receives

The marketplace receives `checkout.succeeded`, `checkout.failed`, `checkout.expired` and `checkout.refunded`.

```http
POST <your webhook url>
Content-Type: application/json
X-Anbarr-Event-Id: evt_…
X-Anbarr-Event-Type: checkout.succeeded
X-Anbarr-Signature: sha256=<hex HMAC-SHA256(webhook secret, raw body)>

{"id":"evt_…","type":"checkout.succeeded","created_at":"…","data":{"checkout_id":"chk_…","status":"succeeded",
 "journal_id":"…","amount_minor":25000,"refunded_minor":0,"currency":"SLE","payment_method":"mobile_money",
 "payment_code":"ABU-SL-48213","rail":"orange-money","rail_reference":"SANDBOX-…","failure_reason":null,
 "metadata":{"order_id":"ord_42"}}}
```

How to handle a webhook:

1. Compute the HMAC over the **raw** body bytes, before parsing the JSON, and compare it in constant time.
2. De-duplicate on `id`. Delivery is at-least-once.
3. Answer `2xx` quickly. Anything else is retried after about 1 minute, then 2, 4, 8 and so on, capped at 6 hours, up to 10 attempts. After that the event is dead-lettered (`app.webhook_deliveries.status = 'dead'`).

Redirects are not followed. The endpoint must be `https`.

## Configuration

```properties
# merchant identity and webhook endpoint (secrets manager in production)
anbarr.security.merchant-api-keys.abu=<≥16 chars>
anbarr.security.merchant-webhooks.abu.url=https://abumarketplace.shop/api/payments/anbarr/webhook
anbarr.security.merchant-webhooks.abu.secret=<≥32 chars>

# rail callback secret per rail id
anbarr.security.rail-webhook-secrets.orange-money=<secret>
anbarr.security.rail-webhook-secrets.afrimoney=<secret>

# payments
anbarr.payments.mobile-money-mode=disabled   # disabled (default, refuses) | sandbox | monime
anbarr.payments.checkout-ttl-minutes=30
anbarr.payments.webhooks.max-attempts=10
```

The merchant's payout wallet must exist. Bootstrap tier: register the user `<key id>@merchant.anbarrpay.sl` and create its wallet. If a mobile-money collection succeeds before that wallet exists, the checkout is flagged `merchant_wallet_missing` and the rail is asked to redeliver.

## Going live with Monime (Orange Money and Afrimoney)

Orange Money and Afrimoney do not publish a self-serve merchant API in Sierra Leone. [Monime](https://docs.monime.io) is a licensed Sierra Leonean aggregator with one API for both, so Anbarr Pay connects to them through it.

How a payment works: `pay-mobile-money` creates a one-time Monime **payment code** tied to the buyer's phone and the chosen network. The checkout response carries `payer_instruction` (for example "Dial *715*1*12345# on 076123456 and approve"), which the marketplace shows to the buyer. When the buyer approves, Monime calls the webhook, Anbarr Pay checks the signature and the amount, and credits the merchant.

What you need to do (only you can, because it needs your identity and business documents):

1. Create a Monime account at monime.io and finish their business verification.
2. Create a **space**. Copy its space id (`spc-…`).
3. Create a **test** access token (`mon_test_…`) first. Switch to a live token only after the test run below works.
4. Add a webhook pointing at `https://<core-api host>/v1/rails/monime/webhook`, subscribed to `payment_code.completed`, `payment_code.expired`, `payment_code.cancelled`, `payout.completed` and `payout.failed` (the last two settle refunds paid out to buyers' phones). Keep enough balance in the Monime account for refunds: a payout from an empty account fails with `fund_insufficient` and waits for a retry. Copy its signing secret.
5. Check the provider ids for Orange Money and Afrimoney in the Monime dashboard. The defaults here are `m17` (Orange Money) and `m18` (Afrimoney); change them if your dashboard shows different ones.

Configuration (environment variables, from the secrets manager in production, never committed):

```properties
ANBARR_PAYMENTS_MOBILEMONEYMODE=monime
MONIME_ACCESS_TOKEN=mon_test_…           # live token only after testing
MONIME_SPACE_ID=spc-…
MONIME_WEBHOOK_SECRET=<signing secret, ≥32 chars>
# optional
anbarr.payments.monime.provider-ids.orange-money=m17
anbarr.payments.monime.provider-ids.afrimoney=m18
anbarr.payments.monime.code-duration=30m
anbarr.payments.monime.payout-financial-account-id=fac-…   # account refunds are paid from; blank = the space's main account
```

The service refuses to start in `monime` mode if any of these is missing or the base URL is not https. Webhooks older than 5 minutes, unsigned, or signed with the wrong secret get 401 and credit nothing. A redelivered webhook is answered `duplicate`. If the ledger is down, the webhook gets 503 so Monime retries.

Statements for reconciliation: export the day's Monime transactions and save them as `<rail>-<date>.json` (for example `orange_money-2026-12-08.json`: a JSON array of `{"external_reference": "<Monime payment code id>", "amount_minor": 25000, "currency": "SLE", "occurred_at": "2026-12-08T10:15:00Z"}`, money in positive, payouts negative) into the directory named by the ledger's `LEDGER_RECONCILE_STATEMENTS_DIR`. The ledger reconciles every 15 minutes and stores each run in `reconciliation_runs`.

## Testing with the sandbox rail

With `mobile-money-mode=sandbox`, `pay-mobile-money` returns a `SANDBOX-…` reference and nothing moves on a real network. To settle the collection, send the callback the rail would send, signed with that rail's secret:

```bash
BODY='{"status":"success","reference":"SANDBOX-…","amount_minor":25000,"currency":"SLE"}'
TS=$(date +%s)
SIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac "$RAIL_SECRET" -hex | cut -d' ' -f2)
curl -X POST http://localhost:8080/v1/rails/orange-money/callbacks \
  -H "X-Anbarr-Rail: orange-money" -H "X-Anbarr-Event-Id: evt-$TS" \
  -H "X-Anbarr-Timestamp: $TS" -H "X-Anbarr-Signature: $SIG" \
  -H 'Content-Type: application/json' -d "$BODY"
```

Use `"status":"failed"` (or `declined`) to simulate a buyer who rejects the prompt.

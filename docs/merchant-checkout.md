# Merchant checkout: integration guide and status

How a marketplace (ABU Marketplace is the first) takes payments through Anbarr Pay, and what is and is not real yet.

## Status

| Piece | State |
|---|---|
| Checkouts stored in Postgres (`app.checkouts`, migration V2) | Done. Restart-safe, multi-instance-safe, idempotent per merchant. |
| Wallet payment (`/confirm`, buyer session + PIN) | Done. Posts a real ledger journal. |
| Mobile-money payment (`/pay-mobile-money`) | Done against the **sandbox** rail. No live Orange Money / Afrimoney adapter exists. |
| Rail callback → checkout resolution | Done. HMAC-signed callbacks only. Amount and currency are checked before crediting. |
| Refunds | Done in the ledger. A wallet payment goes back to the buyer's wallet. A mobile-money payment goes back to the rail bridge and is reported `refund_payout: pending_rail_disbursement`, because no disbursement adapter exists yet. |
| Outbound webhooks | Done. Transactional outbox, HMAC-signed, exponential backoff, dead-letter. |
| Checkout expiry | Done. Unpaid checkouts expire after `checkout-ttl-minutes` and emit `checkout.expired`. |

### Not done, and outside this change

- **Live rails.** An Orange Money or Afrimoney adapter needs the provider's API contract, merchant credentials and a signed agreement. It implements `MobileMoneyRail`, and nothing else changes.
- **Licensing.** Holding customer money in Sierra Leone requires Bank of Sierra Leone authorisation and a partner-bank escrow arrangement (production-readiness audit §K). Code cannot replace this.
- **Wallet records are still in memory.** `LedgerWalletService` keeps its user → ledger-account map in memory. The ledger keeps the balances safe, but a restart loses the mapping until it is persisted (audit C-1).
- **Stuck collections.** A checkout stays `processing` until its rail callback arrives. A reaper that asks the rail for the status of old processing checkouts needs a live rail's status API.
- **Replay cache.** Rail callback event ids are de-duplicated in memory per instance. Crediting stays idempotent regardless: the ledger key is `collect-<checkout id>` and the state change is conditional.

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
| POST | `/v1/checkouts/{id}/refund` | `{amount_minor?}` | Omit `amount_minor` to refund the remainder. Partial refunds accumulate. |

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
anbarr.payments.mobile-money-mode=disabled   # disabled (default, refuses) | sandbox
anbarr.payments.checkout-ttl-minutes=30
anbarr.payments.webhooks.max-attempts=10
```

The merchant's payout wallet must exist. Bootstrap tier: register the user `<key id>@merchant.anbarrpay.sl` and create its wallet. If a mobile-money collection succeeds before that wallet exists, the checkout is flagged `merchant_wallet_missing` and the rail is asked to redeliver.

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

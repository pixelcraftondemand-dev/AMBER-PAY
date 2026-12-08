-- ANBARR PAY — durable checkouts, mobile-money collection, merchant webhooks.
--
-- V1 created app.checkouts and app.webhook_deliveries from the schema
-- proposal, but no code ever wrote to them and their shape does not match the
-- contract the Core API implements:
--   * merchant identity is the deployment-injected API key id
--     (MerchantApiKeyStore), not an app.merchants row, so a UUID foreign key
--     cannot be satisfied yet;
--   * checkout ids are public "chk_<uuid>" strings;
--   * ledger ids are opaque strings returned by the ledger service;
--   * refunds, mobile-money rail attempts and the exact signed webhook body
--     have to be stored.
-- Both tables are empty in every environment (no writer existed), so they are
-- replaced here rather than altered column by column. V1 stays untouched.

DROP TABLE app.webhook_deliveries;
DROP TABLE app.checkouts;

CREATE TABLE app.checkouts (
  id                 TEXT PRIMARY KEY,            -- "chk_<uuid>"
  merchant_key       TEXT NOT NULL,               -- MerchantApiKeyStore key id
  idempotency_key    TEXT,                        -- merchant-supplied; unique per merchant
  amount_minor       BIGINT NOT NULL CHECK (amount_minor > 0),
  currency           CHAR(3) NOT NULL CHECK (currency IN ('SLE','USD')),
  payment_method     TEXT NOT NULL CHECK (payment_method IN ('wallet','mobile_money','card','bank')),
  status             TEXT NOT NULL DEFAULT 'created'
                     CHECK (status IN ('created','processing','succeeded','failed','cancelled',
                                       'expired','partially_refunded','refunded')),
  buyer_email        TEXT NOT NULL,
  buyer_phone        TEXT NOT NULL,
  buyer_user_id      TEXT,                        -- set when a wallet buyer pays
  payment_code       TEXT NOT NULL,
  return_url         TEXT NOT NULL,
  checkout_url       TEXT NOT NULL,
  metadata           JSONB NOT NULL DEFAULT '{}'::jsonb,
  journal_id         TEXT,                        -- ledger payment journal
  refunded_minor     BIGINT NOT NULL DEFAULT 0
                     CHECK (refunded_minor >= 0 AND refunded_minor <= amount_minor),
  refund_journal_ids TEXT[] NOT NULL DEFAULT '{}',
  rail               TEXT,                        -- orange-money | afrimoney (mobile money only)
  rail_phone         TEXT,
  rail_reference     TEXT,                        -- the rail's id for the collection request
  failure_reason     TEXT,
  expires_at         TIMESTAMPTZ NOT NULL,
  paid_at            TIMESTAMPTZ,
  created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Idempotent creation: one checkout per (merchant, Idempotency-Key), across
-- restarts and across every Core API instance.
CREATE UNIQUE INDEX idx_checkouts_merchant_idem
  ON app.checkouts (merchant_key, idempotency_key) WHERE idempotency_key IS NOT NULL;
-- A rail callback names its reference; it must resolve to exactly one checkout.
CREATE UNIQUE INDEX idx_checkouts_rail_reference
  ON app.checkouts (rail, rail_reference) WHERE rail_reference IS NOT NULL;
CREATE INDEX idx_checkouts_merchant ON app.checkouts (merchant_key, created_at DESC);
CREATE INDEX idx_checkouts_expirable ON app.checkouts (expires_at) WHERE status = 'created';

CREATE TRIGGER trg_checkouts_updated_at BEFORE UPDATE ON app.checkouts
  FOR EACH ROW EXECUTE FUNCTION app.set_updated_at();

-- Outbound merchant webhooks (docs/api.md §11): a transactional outbox. A row
-- is written in the SAME transaction as the state change it reports, so an
-- event can never be lost or announced for a change that rolled back.
CREATE TABLE app.webhook_deliveries (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  event_id         TEXT NOT NULL UNIQUE,          -- "evt_<uuid>", also inside the body
  merchant_key     TEXT NOT NULL,
  event_type       TEXT NOT NULL
                   CHECK (event_type IN ('checkout.succeeded','checkout.failed',
                                         'checkout.expired','checkout.refunded')),
  checkout_id      TEXT REFERENCES app.checkouts(id),
  url              TEXT NOT NULL,
  body             TEXT NOT NULL,                 -- the exact bytes signed and sent
  signature        TEXT NOT NULL,                 -- "sha256=<hex HMAC-SHA256(secret, body)>"
  status           TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','delivered','dead')),
  attempts         INT NOT NULL DEFAULT 0,
  next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_status_code INT,
  last_error       TEXT,
  delivered_at     TIMESTAMPTZ,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_webhook_deliveries_due
  ON app.webhook_deliveries (next_attempt_at) WHERE status = 'pending';
CREATE INDEX idx_webhook_deliveries_checkout ON app.webhook_deliveries (checkout_id);

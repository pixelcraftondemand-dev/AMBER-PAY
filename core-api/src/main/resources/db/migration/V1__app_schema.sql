-- ANBARR PAY — application schema (Java-owned; docs/schema.md §2)
--
-- Deviations from the doc, all deliberate:
-- 1. CITEXT is replaced by TEXT + UNIQUE lower(...) expression indexes:
--    identical case-insensitive uniqueness without a per-database extension
--    dependency (this migration must run clean on any postgres:16).
-- 2. References into the ledger schema (journal_id, hold_id,
--    float_account_id) are logical UUID columns with indexes, NOT foreign
--    keys — docs/schema.md §3 requires the app role to have no access to
--    `ledger`, and the ledger's migrations are Rust-owned. Correlation is
--    enforced in code and verified by reconciliation.
-- 3. app.audit_events is included here (the audit-log design lives in
--    docs/authorization.md): the table must exist before any audit write
--    path lands, and it is append-only by policy.
-- 4. Cross-schema role grants (anbarr_app role, etc.) are deployment
--    concerns and intentionally not in this migration.
--
-- Conventions (doc §"Conventions"): UUID PKs via gen_random_uuid() (built-in
-- since PG13), TIMESTAMPTZ everywhere, money as BIGINT minor units, status
-- TEXT with CHECK constraints, created_at on every mutation table,
-- updated_at on mutable tables (maintained by trigger).

CREATE SCHEMA IF NOT EXISTS app;

-- updated_at maintenance ----------------------------------------------------

CREATE OR REPLACE FUNCTION app.set_updated_at() RETURNS trigger AS $$
BEGIN
  NEW.updated_at := now();
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- users ----------------------------------------------------------------------

CREATE TABLE app.users (
  id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  email          TEXT UNIQUE,                -- see deviation 1: case handled by lower() index
  phone          VARCHAR(20) UNIQUE,         -- E.164
  full_name      TEXT NOT NULL,
  password_hash  TEXT NOT NULL,
  pin_hash       TEXT,                       -- argon2; set via PIN enrollment
  kyc_status     TEXT NOT NULL DEFAULT 'unverified'
                 CHECK (kyc_status IN ('unverified','pending','verified','rejected')),
  id_type        TEXT CHECK (id_type IN ('national_id','passport','driver_license','voter_card')),
  id_number      TEXT,
  id_verified_at TIMESTAMPTZ,
  status         TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','suspended','closed')),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Case-insensitive email uniqueness (CITEXT replacement; deviation 1).
CREATE UNIQUE INDEX idx_users_email_ci ON app.users (lower(email));

CREATE TRIGGER trg_users_updated_at BEFORE UPDATE ON app.users
  FOR EACH ROW EXECUTE FUNCTION app.set_updated_at();

-- merchants / agents / staff roles -------------------------------------------

CREATE TABLE app.merchants (
  id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id        UUID NOT NULL UNIQUE REFERENCES app.users(id),  -- single-login model
  legal_name     TEXT NOT NULL,
  api_key_hash   TEXT,
  webhook_url    TEXT,
  webhook_secret TEXT,                        -- HMAC key for outbound webhooks
  status         TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','suspended','closed')),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE app.agents (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id          UUID NOT NULL UNIQUE REFERENCES app.users(id),
  float_account_id UUID NOT NULL,             -- logical ref → ledger.accounts (deviation 2)
  commission_bps   INTEGER NOT NULL DEFAULT 50 CHECK (commission_bps BETWEEN 0 AND 10000),
  status           TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','suspended','closed')),
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_agents_float_account ON app.agents (float_account_id);

CREATE TABLE app.user_roles (
  user_id UUID NOT NULL REFERENCES app.users(id),
  role    TEXT NOT NULL CHECK (role IN ('admin','ops','support')),
  PRIMARY KEY (user_id, role)
);

-- sessions & OTPs -------------------------------------------------------------

CREATE TABLE app.refresh_tokens (
  id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id    UUID NOT NULL REFERENCES app.users(id),
  token_hash TEXT NOT NULL,
  ip         INET,
  user_agent TEXT,
  expires_at TIMESTAMPTZ NOT NULL,
  revoked_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_refresh_tokens_user   ON app.refresh_tokens (user_id);
CREATE UNIQUE INDEX idx_refresh_tokens_hash ON app.refresh_tokens (token_hash);
CREATE INDEX idx_refresh_tokens_active ON app.refresh_tokens (user_id, expires_at)
  WHERE revoked_at IS NULL;

CREATE TABLE app.otp_codes (
  id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id     UUID NOT NULL REFERENCES app.users(id),
  purpose     TEXT NOT NULL,                  -- login_mfa | pin_change | password_reset | profile_change | verify_phone
  code_hash   TEXT NOT NULL,                  -- never plaintext
  attempts    INT NOT NULL DEFAULT 0,
  expires_at  TIMESTAMPTZ NOT NULL,
  consumed_at TIMESTAMPTZ,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_otp_codes_user_purpose ON app.otp_codes (user_id, purpose);
CREATE INDEX idx_otp_codes_open ON app.otp_codes (user_id, purpose, expires_at)
  WHERE consumed_at IS NULL;

-- KYC documents ----------------------------------------------------------------

CREATE TABLE app.kyc_documents (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id       UUID NOT NULL REFERENCES app.users(id),
  document_type TEXT NOT NULL,
  file_key      TEXT NOT NULL,                -- object-store key (never the file itself)
  status        TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','approved','rejected')),
  reviewed_by   UUID REFERENCES app.users(id),
  reviewed_at   TIMESTAMPTZ,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_kyc_documents_user ON app.kyc_documents (user_id);
CREATE INDEX idx_kyc_documents_pending ON app.kyc_documents (status, created_at)
  WHERE status = 'pending';

-- Domain state machines (Java-owned; ledger truth lives in ledger.journals) -----

CREATE TABLE app.checkouts (
  id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  merchant_id     UUID NOT NULL REFERENCES app.merchants(id),
  amount_minor    BIGINT NOT NULL CHECK (amount_minor > 0),
  currency        CHAR(3) NOT NULL,
  payment_method  TEXT NOT NULL CHECK (payment_method IN ('wallet','mobile_money','card','bank')),
  status          TEXT NOT NULL DEFAULT 'created'
                  CHECK (status IN ('created','requires_payment','processing','succeeded','failed','cancelled','expired')),
  buyer_email     TEXT,
  buyer_phone     VARCHAR(20),
  payment_code    TEXT,
  hold_id         UUID,                       -- logical ref → ledger.holds (deviation 2)
  journal_id      UUID,                       -- logical ref → ledger.journals (deviation 2)
  idempotency_key TEXT NOT NULL,
  metadata        JSONB,
  expires_at      TIMESTAMPTZ,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (merchant_id, idempotency_key)
);

CREATE INDEX idx_checkouts_merchant ON app.checkouts (merchant_id, created_at DESC);
CREATE INDEX idx_checkouts_payment_code ON app.checkouts (payment_code) WHERE payment_code IS NOT NULL;
CREATE INDEX idx_checkouts_open ON app.checkouts (status, expires_at)
  WHERE status IN ('created','requires_payment','processing');

CREATE TRIGGER trg_checkouts_updated_at BEFORE UPDATE ON app.checkouts
  FOR EACH ROW EXECUTE FUNCTION app.set_updated_at();

CREATE TABLE app.transfers (
  id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  sender_id       UUID NOT NULL REFERENCES app.users(id),
  recipient_id    UUID NOT NULL REFERENCES app.users(id),
  amount_minor    BIGINT NOT NULL CHECK (amount_minor > 0),
  currency        CHAR(3) NOT NULL,
  status          TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','posted','failed','void')),
  otp_required    BOOLEAN NOT NULL DEFAULT false,
  otp_verified_at TIMESTAMPTZ,
  journal_id      UUID,                       -- logical ref → ledger.journals (deviation 2)
  idempotency_key TEXT NOT NULL,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_transfers_sender    ON app.transfers (sender_id, created_at DESC);
CREATE INDEX idx_transfers_recipient ON app.transfers (recipient_id, created_at DESC);
CREATE INDEX idx_transfers_pending   ON app.transfers (status, created_at) WHERE status = 'pending';

CREATE TRIGGER trg_transfers_updated_at BEFORE UPDATE ON app.transfers
  FOR EACH ROW EXECUTE FUNCTION app.set_updated_at();

CREATE TABLE app.topups (
  id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id           UUID NOT NULL REFERENCES app.users(id),
  rail              TEXT NOT NULL CHECK (rail IN ('orange_money','afrimoney')),
  destination_phone VARCHAR(20) NOT NULL,
  amount_minor      BIGINT NOT NULL CHECK (amount_minor > 0),
  currency          CHAR(3) NOT NULL,
  status            TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','posted','failed','void')),
  journal_id        UUID,                     -- logical ref → ledger.journals (deviation 2)
  idempotency_key   TEXT NOT NULL,
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_topups_user ON app.topups (user_id, created_at DESC);
CREATE INDEX idx_topups_pending ON app.topups (status, created_at) WHERE status = 'pending';

CREATE TRIGGER trg_topups_updated_at BEFORE UPDATE ON app.topups
  FOR EACH ROW EXECUTE FUNCTION app.set_updated_at();

CREATE TABLE app.cash_movements (
  id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  agent_id        UUID NOT NULL REFERENCES app.agents(id),
  direction       TEXT NOT NULL CHECK (direction IN ('cash_in','cash_out')),
  user_id         UUID NOT NULL REFERENCES app.users(id),   -- counterparty
  amount_minor    BIGINT NOT NULL CHECK (amount_minor > 0),
  currency        CHAR(3) NOT NULL,
  status          TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','posted','failed','void')),
  journal_id      UUID,                       -- logical ref → ledger.journals (deviation 2)
  idempotency_key TEXT NOT NULL,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_cash_movements_agent ON app.cash_movements (agent_id, created_at DESC);
CREATE INDEX idx_cash_movements_pending ON app.cash_movements (status, created_at) WHERE status = 'pending';

CREATE TRIGGER trg_cash_movements_updated_at BEFORE UPDATE ON app.cash_movements
  FOR EACH ROW EXECUTE FUNCTION app.set_updated_at();

-- Rails link -------------------------------------------------------------------

CREATE TABLE app.rail_transactions (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  rail             TEXT NOT NULL,             -- orange_money | afrimoney | card | bank
  journal_id       UUID NOT NULL,             -- logical ref → ledger.journals (deviation 2)
  rail_reference   TEXT,                      -- external id from the rail
  rail_status      TEXT,
  request_payload  JSONB,
  response_payload JSONB,
  amount_minor     BIGINT NOT NULL CHECK (amount_minor > 0),
  currency         CHAR(3) NOT NULL,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (rail, rail_reference)
);

CREATE INDEX idx_rail_transactions_journal ON app.rail_transactions (journal_id);

-- Outbound webhook deliveries ----------------------------------------------------

CREATE TABLE app.webhook_deliveries (
  id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  merchant_id     UUID NOT NULL REFERENCES app.merchants(id),
  event_type      TEXT NOT NULL,              -- checkout.succeeded | transfer.completed | ...
  payload         JSONB NOT NULL,
  signature       TEXT NOT NULL,              -- HMAC-SHA256
  status          TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','delivered','failed','dead')),
  attempts        INT NOT NULL DEFAULT 0,
  next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_error      TEXT,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_webhook_pending ON app.webhook_deliveries (status, next_attempt_at)
  WHERE status = 'pending';

-- Notifications ------------------------------------------------------------------

CREATE TABLE app.notifications (
  id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id    UUID NOT NULL REFERENCES app.users(id),
  channel    TEXT NOT NULL CHECK (channel IN ('email','sms')),
  template   TEXT NOT NULL,
  params     JSONB,
  status     TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','sent','failed')),
  sent_at    TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_notifications_user ON app.notifications (user_id, created_at DESC);
CREATE INDEX idx_notifications_pending ON app.notifications (status, created_at)
  WHERE status = 'pending';

-- Fraud / velocity / reconciliation ------------------------------------------------

CREATE TABLE app.velocity_limits (
  id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  scope          TEXT NOT NULL,               -- user | merchant | agent | global
  key            TEXT NOT NULL,               -- daily_send_minor | daily_checkout_count | ...
  limit_value    BIGINT NOT NULL,
  window_seconds INT NOT NULL CHECK (window_seconds > 0),
  action         TEXT NOT NULL DEFAULT 'block' CHECK (action IN ('block','challenge_otp')),
  enabled        BOOLEAN NOT NULL DEFAULT true,
  UNIQUE (scope, key)
);

CREATE TABLE app.fraud_rule_hits (
  id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id    UUID REFERENCES app.users(id),
  rule       TEXT NOT NULL,
  decision   TEXT NOT NULL CHECK (decision IN ('allow','block','challenge')),
  data       JSONB,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_fraud_rule_hits_user ON app.fraud_rule_hits (user_id, created_at DESC);

CREATE TABLE app.reconciliation_runs (
  id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  rail         TEXT NOT NULL,
  period_start TIMESTAMPTZ NOT NULL,
  period_end   TIMESTAMPTZ NOT NULL,
  status       TEXT NOT NULL DEFAULT 'running'
               CHECK (status IN ('running','completed','completed_with_errors')),
  counts       JSONB,          -- {matched, missing_internal, missing_external, amount_mismatch}
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  completed_at TIMESTAMPTZ
);

CREATE TABLE app.reconciliation_items (
  id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  run_id       UUID NOT NULL REFERENCES app.reconciliation_runs(id),
  internal_ref TEXT,            -- journal id / reference
  external_ref TEXT,            -- rail statement line ref
  amount_minor BIGINT,
  currency     CHAR(3),
  match_status TEXT NOT NULL
               CHECK (match_status IN ('matched','missing_internal','missing_external','amount_mismatch')),
  notes        TEXT,
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_recon_items_run ON app.reconciliation_items (run_id);

-- Fees & FX --------------------------------------------------------------------------

CREATE TABLE app.fee_configs (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  name             TEXT NOT NULL,
  percentage_bps   INTEGER NOT NULL CHECK (percentage_bps > 0),  -- 50 = 0.5%
  applies_to       TEXT NOT NULL,          -- checkout | p2p | topup | cash_in | cash_out | all
  charged_to       TEXT NOT NULL DEFAULT 'payer' CHECK (charged_to IN ('payer','merchant')),
  rail             TEXT,                   -- NULL = all rails
  min_amount_minor BIGINT,
  max_amount_minor BIGINT,
  enabled          BOOLEAN NOT NULL DEFAULT true,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_fee_configs_applies ON app.fee_configs (applies_to, enabled);

CREATE TABLE app.fx_rates (
  id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  base_currency  CHAR(3) NOT NULL,
  quote_currency CHAR(3) NOT NULL,
  rate           NUMERIC(18,8) NOT NULL,
  effective_from TIMESTAMPTZ NOT NULL,
  effective_to   TIMESTAMPTZ,
  source         TEXT
);

CREATE INDEX idx_fx_rates_lookup ON app.fx_rates (base_currency, quote_currency, effective_from DESC);

-- Audit (append-only; deviation 3) -----------------------------------------------------

CREATE TABLE app.audit_events (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  actor_user_id UUID REFERENCES app.users(id),
  action        TEXT NOT NULL,              -- e.g. auth.login, transfer.created, pin.changed
  resource_type TEXT,
  resource_id   TEXT,
  ip            INET,
  user_agent    TEXT,
  data          JSONB,                      -- context; never secrets
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_audit_actor   ON app.audit_events (actor_user_id, created_at DESC);
CREATE INDEX idx_audit_resource ON app.audit_events (resource_type, resource_id);

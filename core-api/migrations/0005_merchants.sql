-- Roadmap marketplace integration: additive merchant identity and API-key
-- primitives (docs/authorization.md §§1/7, docs/api.md §5).
-- Financial truth remains in the ledger; merchants own app-domain metadata only.

CREATE TABLE IF NOT EXISTS merchants (
    id UUID PRIMARY KEY,
    owner_user_id UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    name TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    webhook_url TEXT,
    webhook_secret_hash TEXT,
    settlement_wallet_account_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (owner_user_id)
);

CREATE TABLE IF NOT EXISTS merchant_api_keys (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id) ON DELETE CASCADE,
    key_prefix TEXT NOT NULL,
    key_hash TEXT NOT NULL,
    scopes TEXT[] NOT NULL DEFAULT '{}',
    environment TEXT NOT NULL DEFAULT 'sandbox',
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (key_hash),
    CHECK (environment IN ('sandbox', 'production'))
);

CREATE INDEX IF NOT EXISTS idx_merchants_owner ON merchants(owner_user_id);
CREATE INDEX IF NOT EXISTS idx_merchant_api_keys_hash
    ON merchant_api_keys(key_hash) WHERE revoked_at IS NULL;

CREATE TABLE IF NOT EXISTS checkouts (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id) ON DELETE RESTRICT,
    buyer_user_id UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    buyer_email TEXT,
    buyer_phone TEXT,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency CHAR(3) NOT NULL,
    payment_method TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'created',
    payment_code TEXT,
    hold_id UUID,
    journal_id UUID,
    idempotency_key TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    return_url TEXT,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (merchant_id, idempotency_key),
    CHECK (payment_method IN ('wallet', 'mobile_money', 'card', 'bank')),
    CHECK (status IN ('created', 'requires_payment', 'processing', 'succeeded',
                      'failed', 'cancelled', 'expired', 'refunded'))
);

CREATE INDEX IF NOT EXISTS idx_checkouts_merchant_created
    ON checkouts(merchant_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_checkouts_buyer
    ON checkouts(buyer_user_id, created_at DESC);

CREATE TABLE IF NOT EXISTS checkout_refunds (
    id UUID PRIMARY KEY,
    checkout_id UUID NOT NULL REFERENCES checkouts(id) ON DELETE RESTRICT,
    idempotency_key TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    journal_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (checkout_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_checkout_refunds_checkout
    ON checkout_refunds(checkout_id, created_at);

CREATE TABLE IF NOT EXISTS webhook_deliveries (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id) ON DELETE RESTRICT,
    checkout_id UUID NOT NULL REFERENCES checkouts(id) ON DELETE RESTRICT,
    event_type TEXT NOT NULL,
    payload JSONB NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    delivered_at TIMESTAMPTZ,
    dead_lettered_at TIMESTAMPTZ,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_webhook_event_once
    ON webhook_deliveries(merchant_id, checkout_id, event_type);
CREATE INDEX IF NOT EXISTS idx_webhook_due
    ON webhook_deliveries(next_attempt_at)
    WHERE delivered_at IS NULL AND dead_lettered_at IS NULL;

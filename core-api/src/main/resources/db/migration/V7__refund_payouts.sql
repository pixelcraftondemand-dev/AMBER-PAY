-- Refund payouts: when a mobile-money payment is refunded, the ledger takes the money back
-- from the merchant into the rail bridge, and the rail then pays it out to the phone that
-- paid. One row per payout to the phone; a refund that fails at the rail can be retried.
CREATE TABLE app.refund_payouts (
    id              TEXT PRIMARY KEY,
    checkout_id     TEXT NOT NULL REFERENCES app.checkouts(id),
    -- The refund's ledger idempotency key: one payout per refund, however often it is retried.
    refund_key      TEXT NOT NULL,
    refund_journal  TEXT NOT NULL,
    amount_minor    BIGINT NOT NULL CHECK (amount_minor > 0),
    currency        TEXT NOT NULL,
    rail            TEXT NOT NULL,
    phone           TEXT NOT NULL,
    status          TEXT NOT NULL CHECK (status IN ('pending', 'processing', 'completed', 'failed')),
    -- True when the rail itself said the payout failed (safe to retry with a new key).
    -- False when the rail could not be reached: a retry reuses the same key, so a payout the
    -- rail did accept is never sent twice.
    failure_confirmed BOOLEAN NOT NULL DEFAULT false,
    attempt         INT NOT NULL DEFAULT 1,
    rail_reference  TEXT UNIQUE,
    failure_reason  TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (refund_key)
);

CREATE INDEX refund_payouts_checkout_idx ON app.refund_payouts (checkout_id, created_at);

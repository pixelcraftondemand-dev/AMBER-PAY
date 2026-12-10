-- Top-ups (mobile money into a wallet) and withdrawals (wallet out to mobile money).
--
-- Top-up: the rail is asked to collect (Monime payment code); the wallet is credited from the
-- rail bridge only when a signed rail callback confirms the money arrived.
-- Withdrawal: the wallet is debited to the rail bridge FIRST (the ledger refuses an overdraft),
-- then the rail pays the phone. A payout the rail says failed is reversed back to the wallet;
-- one the rail never answered is resent with the SAME idempotency key, never refunded blind.
CREATE TABLE app.wallet_rail_movements (
    id                TEXT PRIMARY KEY,
    kind              TEXT NOT NULL CHECK (kind IN ('topup', 'withdrawal')),
    user_id           UUID NOT NULL,
    wallet_id         UUID NOT NULL,
    rail              TEXT NOT NULL,
    phone             TEXT NOT NULL,
    amount_minor      BIGINT NOT NULL CHECK (amount_minor > 0),
    currency          CHAR(3) NOT NULL,
    status            TEXT NOT NULL CHECK (status IN ('pending', 'processing', 'completed', 'failed')),
    idempotency_key   TEXT NOT NULL,
    rail_reference    TEXT UNIQUE,
    payer_instruction TEXT,
    journal_id        TEXT,
    reversal_journal  TEXT,
    failure_reason    TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, kind, idempotency_key)
);

CREATE INDEX idx_wallet_rail_movements_user ON app.wallet_rail_movements (user_id, created_at DESC);
CREATE INDEX idx_wallet_rail_movements_unsent ON app.wallet_rail_movements (kind, status)
    WHERE status = 'processing' AND rail_reference IS NULL;

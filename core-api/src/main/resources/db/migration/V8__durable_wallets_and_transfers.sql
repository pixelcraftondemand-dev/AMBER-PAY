-- Wallets and transfers were process memory in the Core API: a restart forgot which ledger
-- account belonged to which user (the next request created a new, empty wallet and stranded
-- the old balance) and forgot every transfer. The ledger already keeps balances and entries;
-- this keeps the two links the Core API owns.

-- user → ledger account. The ledger's CreateAccount is idempotent per
-- (owner, type, currency), so this row can always be rebuilt from the ledger.
CREATE TABLE app.wallets (
    account_id  UUID PRIMARY KEY,
    user_id     UUID NOT NULL,
    currency    CHAR(3) NOT NULL,
    name        TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, currency)
);
CREATE INDEX idx_wallets_user ON app.wallets (user_id, created_at);

-- The V1 transfers table predates the transfer flow; it gains what the API reports.
ALTER TABLE app.transfers
    ADD COLUMN fee_minor  BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN tax_minor  BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN note       TEXT,
    ADD COLUMN state      TEXT NOT NULL DEFAULT 'PENDING';
CREATE UNIQUE INDEX uq_transfers_sender_key ON app.transfers (sender_id, idempotency_key);
-- Ledger journal ids are opaque strings to the Core API.
ALTER TABLE app.transfers ALTER COLUMN journal_id TYPE TEXT;

-- Self-service freeze (Security screen): while set, the account can sign in and look but
-- cannot move money. Unfreezing needs the password.
ALTER TABLE app.users ADD COLUMN frozen_at TIMESTAMPTZ;

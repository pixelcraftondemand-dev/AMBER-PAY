-- DealGuard: a merchant may ask for a checkout's money to be held until the deal is done.
--
-- The payment still credits the merchant's wallet, and the same amount is immediately
-- placed on a ledger hold (moved to the platform hold_escrow account), so the merchant can
-- see it but not spend or withdraw it. The merchant's marketplace releases the hold when
-- the buyer has the goods; a refund releases it first and then reverses the payment.
ALTER TABLE app.checkouts
  ADD COLUMN escrow             BOOLEAN NOT NULL DEFAULT false,
  ADD COLUMN escrow_status      TEXT
                                CHECK (escrow_status IN ('held', 'released', 'refunded')),
  ADD COLUMN escrow_hold_id     TEXT,
  ADD COLUMN escrow_released_at TIMESTAMPTZ;

ALTER TABLE app.webhook_deliveries DROP CONSTRAINT IF EXISTS webhook_deliveries_event_type_check;
ALTER TABLE app.webhook_deliveries ADD CONSTRAINT webhook_deliveries_event_type_check
  CHECK (event_type IN ('checkout.succeeded', 'checkout.failed', 'checkout.expired',
                        'checkout.refunded', 'checkout.released'));

-- ANBARR PAY — Monime mobile-money rail (Orange Money / Afrimoney via docs.monime.io).
--
-- payer_instruction: what the buyer must do to pay a processing checkout. Monime collects
-- through one-time USSD payment codes, so this holds e.g. "Dial *715*123456# ...". Cleared
-- with the rest of the rail attempt when the rail never accepted the request.
--
-- rail_webhook_events: provider event ids already applied. Monime retries deliveries and may
-- send them out of order; a repeat must be acknowledged without being applied twice. The row
-- is deleted again when applying the event failed, so the redelivery is processed.

ALTER TABLE app.checkouts ADD COLUMN payer_instruction TEXT;

CREATE TABLE app.rail_webhook_events (
  provider    TEXT NOT NULL,
  event_id    TEXT NOT NULL,
  received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (provider, event_id)
);

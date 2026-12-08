-- ANBARR PAY — roles, audit trail and KYC (audit GAP-002, GAP-003, GAP-004).
--
-- Roles: app.user_roles already exists (admin, ops, support). KYC review belongs to a
-- compliance role (docs/kyc-aml.md §1.3), so it is added.
ALTER TABLE app.user_roles DROP CONSTRAINT IF EXISTS user_roles_role_check;
ALTER TABLE app.user_roles ADD CONSTRAINT user_roles_role_check
  CHECK (role IN ('admin','ops','support','compliance'));

-- Audit: app.audit_events is append-only by design. Enforce it in the database, so neither a
-- bug nor a compromised service account can rewrite history through the app's connection.
CREATE OR REPLACE FUNCTION app.audit_events_append_only() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'app.audit_events is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_events_append_only
  BEFORE UPDATE OR DELETE ON app.audit_events
  FOR EACH ROW EXECUTE FUNCTION app.audit_events_append_only();

-- Actors are not always app users (merchants authenticate with API keys), so the actor is
-- also recorded as text; actor_user_id stays for user actions.
ALTER TABLE app.audit_events ADD COLUMN actor TEXT;
CREATE INDEX idx_audit_action ON app.audit_events (action, created_at DESC);

-- KYC (docs/kyc-aml.md §1): statuses gain review_required and expired; NIN is a first-class
-- identity field for Sierra Leone; the tier drives transaction limits.
ALTER TABLE app.users DROP CONSTRAINT IF EXISTS users_kyc_status_check;
ALTER TABLE app.users ADD CONSTRAINT users_kyc_status_check
  CHECK (kyc_status IN ('unverified','pending','review_required','verified','rejected','expired'));
ALTER TABLE app.users ADD COLUMN nin TEXT;
ALTER TABLE app.users ADD COLUMN kyc_tier SMALLINT NOT NULL DEFAULT 0 CHECK (kyc_tier BETWEEN 0 AND 2);
ALTER TABLE app.users ADD COLUMN kyc_rejection_reason TEXT;
ALTER TABLE app.users ADD COLUMN kyc_submitted_at TIMESTAMPTZ;

ALTER TABLE app.kyc_documents ADD COLUMN rejection_reason TEXT;

-- Daily limit usage per user and currency. A payment reserves its amount here atomically
-- before it posts (UPDATE ... WHERE sent + amount <= limit), so parallel payments cannot both
-- slip under the limit; a payment the ledger rejects gives its reservation back.
CREATE TABLE app.limit_usage (
  user_id    TEXT NOT NULL,
  day        DATE NOT NULL,
  currency   CHAR(3) NOT NULL,
  sent_minor BIGINT NOT NULL DEFAULT 0 CHECK (sent_minor >= 0),
  PRIMARY KEY (user_id, day, currency)
);

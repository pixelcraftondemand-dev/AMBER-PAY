-- Roadmap goal 1: email-first OTP authentication via Resend
-- (docs/authentication.md §10, docs/api.md §1). Existing phone identities and
-- OTP rows remain valid; new accounts may be email-only.

ALTER TABLE users ALTER COLUMN phone DROP NOT NULL;
ALTER TABLE users ADD COLUMN email TEXT;

CREATE UNIQUE INDEX idx_users_email_lower
    ON users (lower(email))
    WHERE email IS NOT NULL;

ALTER TABLE users
    ADD CONSTRAINT users_contact_identity_check
    CHECK (phone IS NOT NULL OR email IS NOT NULL);

ALTER TABLE otp_codes ALTER COLUMN phone DROP NOT NULL;
ALTER TABLE otp_codes ADD COLUMN email TEXT;

ALTER TABLE otp_codes
    ADD CONSTRAINT otp_codes_single_destination_check
    CHECK ((phone IS NULL) <> (email IS NULL));

CREATE INDEX idx_otp_codes_email_purpose
    ON otp_codes (email, purpose, created_at DESC)
    WHERE email IS NOT NULL;

ALTER TABLE transfers ADD COLUMN recipient_handle TEXT;
UPDATE transfers SET recipient_handle = recipient_phone;
ALTER TABLE transfers ALTER COLUMN recipient_handle SET NOT NULL;

-- ANBARR PAY — durable auth state (audit C-1, C-12).
--
-- Sessions, PIN tokens, PIN lockouts, OTP challenges, MFA secrets and login throttling were
-- process memory: a restart logged everyone out, cleared every lockout and switched MFA off,
-- and two instances could not share any of it. They now live here.
--
-- One generic table keeps the stores' logic unchanged (see auth/AuthState.java):
--   namespace  which store (session.access, pin.state, otp.challenge, ...)
--   key        the lookup key; for tokens a SHA-256 hash, never the token itself
--   owner      the user the row belongs to, so all of a user's sessions revoke together
--   value      the store's record as JSON
--   expires_at rows past it are invisible to reads and swept by the service
--
-- Read-modify-write updates (PIN and OTP attempt counters) take a row lock, so parallel
-- guesses are serialized and cannot slip past the attempt limits.

CREATE TABLE app.auth_state (
  namespace  TEXT NOT NULL,
  key        TEXT NOT NULL,
  owner      TEXT,
  value      JSONB NOT NULL,
  expires_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (namespace, key)
);

CREATE INDEX idx_auth_state_owner ON app.auth_state (namespace, owner);
CREATE INDEX idx_auth_state_expiry ON app.auth_state (expires_at) WHERE expires_at IS NOT NULL;

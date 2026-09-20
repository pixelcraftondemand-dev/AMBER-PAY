# ANBARR PAY — Production-Readiness Gap Analysis

> **Snapshot:** 2026-09-19, branch `remediation/amberpay-scope-and-security`.
> Test counts and file states below reflect that moment; re-verify before
> acting on anything in here. This document describes engineering gaps only.
> **Nothing in it is a claim that ANBARR PAY is licensed, regulated, compliant,
> or production-ready** — see §4 and `production-readiness.md` §4 for the items
> no code can clear.

Status key: ✅ **implemented + verified** · 🔶 **built, gap remains / in flight,
not landed** · ⛔ **designed only or not started** · 🛑 **go-live blocker**.

---

## 1. State of the code at snapshot

| Area | State | Evidence |
|---|---|---|
| Rust ledger | ✅ | Engine, holds, reversals/refunds, idempotency, gRPC server, reconciliation, concurrency tests — all green in CI. |
| Sandbox provider | 🔶 | `ledger/src/sandbox.rs` + `ledger/tests/sandbox.rs` written; 6/11 tests green, 5 DB-backed tests pending a running Postgres (`docker compose up -d`). Not committed. |
| Java core (auth/MFA/state machine) | 🔶 | PIN store (Argon2 + lockouts), OTP, TOTP, MFA gate, rate limiter, `TransactionState` machine, honest-PENDING ledger service — written but **red**: 67 tests, 10 failures + 9 errors at snapshot. Not committed. |
| Web client | ✅ | Every `ux-flows.md` §1 journey implemented; 68/68 tests, typecheck + production build green. Talks to Core API endpoints that don't exist yet — screens show honest pending/error states by design (§73). |
| CI/CD | ✅ | fmt/clippy/tests/coverage/audit/gitleaks/Trivy/compose smoke test; protected `production` environment. |
| End-to-end product | ⛔ | No request can complete against the real system: the Core API persists nothing and most endpoints the web client calls are not served. |

**The one-line summary:** the money-correctness core is genuinely solid; the
platform around it is roughly at "sophisticated prototype."

---

## 2. Missing subsystems — must be built (in dependency order)

### 2.1 Persistence — the single biggest gap ⛔

The entire Java core runs on in-memory maps (`AuthUserStore`,
`AuthSessionStore`, `TransactionPinStore`, `MfaStore`, `OtpService`,
`LoginRateLimiter`). Consequences:

- a restart wipes every user, session, PIN, OTP, and MFA enrollment;
- more than one Core API instance is impossible (no shared state);
- nothing survives a crash; no recovery story.

The `app` schema (users, sessions/refresh tokens, OTP codes, transfers,
checkouts, KYC documents, fraud tables, webhook deliveries, notifications —
~25 tables in `schema.md` §2) exists only as SQL in a doc. **No migrations
have been written.** Everything in §2.2–2.9 ultimately depends on this.

### 2.2 `ledger_events` outbox consumer ⛔

The outbox is written (same transaction as its journal) and consumed by
nothing. Until the consumer exists the Core API never learns that a transfer
posted, and the transaction state machine cannot advance past `PENDING` from
ledger events.

### 2.3 SMS/email delivery ⛔

OTP and password reset are now core to authentication, and no SMS/email
provider is integrated. This is a hard dependency for **login itself**, not a
nice-to-have. Design: `security-controls.md` (notifications), `schema.md`
(`app.notifications`).

### 2.4 Authorization/RBAC ⛔

Matrix designed (`authorization.md`); zero enforcement in the Java core — no
role model, no per-endpoint guards, no admin/support separation.

### 2.5 Audit logging ⛔

No audit table, no writes (gate item #14). Compliance requirement, not
optional. Design: `security-controls.md` §4.

### 2.6 KYC pipeline ⛔

Document upload → object storage → review workflow. The web screen is a shell;
there is no S3/storage integration, no reviewer tooling backed by real data.

### 2.7 Fraud/velocity engine ⛔

`app.velocity_limits` / `app.fraud_rule_hits` designed; nothing implemented
(gate item #8). Design: `fraud-risk.md`.

### 2.8 Outbound webhook dispatcher to merchants ⛔

`app.webhook_deliveries` designed (retries, dead-lettering, HMAC); no
dispatcher exists. Merchants cannot be notified of anything.

### 2.9 Real rail integration ⛔

The Orange Money adapter is the first real rail. The sandbox now simulates the
rail surface; the real HTTP client, credentials, IP allow-listing, and (see §4)
the signed agreement do not exist. Gate item #11.

### 2.10 Merchant API key authentication ⛔

The web UI issues keys (secret shown once); no server-side authentication for
the merchant server-to-server API exists.

### 2.11 Crypto/key management ⛔

TLS termination, field-level encryption, key rotation designed
(`security-controls.md` §3), not built (gate item #15).

---

## 3. Engineering hardening — built systems, unproven at scale

- **Load testing: not started** (gate item #30). Zero evidence the ledger holds
  up under production concurrency beyond unit-level tests.
- **E2E coverage:** one compose smoke test (register + login). No Playwright
  suite, no multi-journey end-to-end tests.
- **DR/backup restore drills never executed** (gate items #20/#21) —
  `disaster-recovery.md` is a design until a restore has been rehearsed.
- **Monitoring/alerting** (CloudWatch metrics, PagerDuty on recon/audit drift):
  designed, not wired (gate items #18/#19).
- **Java dependency scanning** (e.g. OWASP dependency-check) missing —
  `cargo audit` covers Rust only (gate item #23 gap). No SAST either.
- **Penetration test + independent security assessment:** gate items #22/#33,
  🛑 before real-money launch.

---

## 4. The part code cannot fix — 🛑 regulatory/licensing

Lead times are **months** and these gate the launch date more than any code.
They should start now, in parallel with §2 work. Canonical list:
`production-readiness.md` §4, `kyc-aml.md` §3, `regulatory-sierra-leone.md` §2.

- **A1** — EMI/custodial-wallet licensing with the Bank of Sierra Leone (or a
  partner-bank structure), segregated escrow.
- **A10** — signed rail agreements with Orange Money / Afrimoney. No agreement
  = no top-ups and no withdrawals, regardless of code state.
- **A4/A5/A7** — sanctions-screening provider and SAR/STR process.
- **A11/R4** — privacy/data-protection review for SL residents.
- **A9** — card PSP selection (deferred, but a real dependency for card
  checkout).

The repo is honest about this (`REGULATORY_REVIEW_REQUIRED`) and correctly so:
none of it can be cleared by shipping code.

---

## 5. Realistic sequencing

1. **Now (days):** land the two in-flight efforts green — fix the red Java
   tests (§1), stand up Postgres and verify the sandbox integration tests,
   commit and review the branch. Don't accumulate more unreviewed surface.
2. **Next (weeks):** persistence — app-schema migrations, DB-backed stores,
   outbox consumer, SMS provider. That is the minimum for one honest
   end-to-end journey (register → login → send money → statement) with state
   that survives a restart.
3. **Then (weeks):** RBAC, audit logging, KYC pipeline, fraud engine, webhook
   dispatcher.
4. **In parallel from day one (months):** licensing, rail agreements, screening
   vendor, penetration-test procurement.
5. **Pre-launch (weeks):** load testing, DR restore drill, observability,
   external security assessment.

---

## 6. Keeping this document honest

Re-run the assessment and update this file whenever one of these happens:

- the in-flight branch lands (update §1 test counts and statuses);
- a §2 subsystem moves to implemented (strike it like `production-readiness.md`
  §2 does with closed items);
- a §4 regulatory item is cleared by the responsible humans (update
  `production-readiness.md` §1 alongside);
- at every production-readiness gate review.

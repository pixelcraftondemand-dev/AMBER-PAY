# ANBARR PAY — Production-Readiness Audit

**Date:** 2026-09-19 · **Branch:** `remediation/amberpay-scope-and-security` · **Method:** repository-level, evidence-driven.
**Evidence standard:** every claim below was verified against source, configuration, or a test run during this audit. Where something could not be verified (noted inline), it is marked **unverified**. Documentation status markers were treated as historical evidence only and several proved stale (§E).
**Runs performed during this audit:** `mvn test` (core-api) · `cargo clippy --all-targets` + `cargo test --lib` (ledger) · `npx vitest run` (web) · static analysis of engine/controller/workflow source. The DB-backed Rust integration suites could **not** be re-run in this environment (no Docker daemon); their status is taken from CI as **unverified here**.

This report assesses engineering, security, operational, integration, and regulatory readiness **separately**. It makes no claim that ANBARR PAY is licensed, compliant, or legally cleared to hold customer money — see §K.

---

## A. Executive Summary

1. **The Rust ledger is real and, on the evidence inspected, sound.** Posting runs inside one Postgres transaction: canonical-order `FOR UPDATE` account locks → balances derived from `entries` → pure `check_funds` → journal insert guarded by a unique `(idempotency_scope, idempotency_key)` constraint plus a `request_hash` replay check → immutable entries → outbox row in the same transaction → snapshot rebuild. Holds, reversals, and refunds serialize on journal/hold row locks with child-existence guards. The gRPC server fails closed on missing/empty auth token in non-dev environments, and the production compose file deliberately does not set `APP_ENV=dev`.

2. **The Java Core API is a prototype wearing a production API's shape.** Every store — users, sessions, refresh tokens, PINs, OTPs, MFA enrollments, rate limits, wallets, transfers, statements, checkouts, agent float — is a `ConcurrentHashMap`. Verified by reading every store class. A restart deletes all users and all transaction records. Two instances cannot share state. The `app` schema of `docs/schema.md` has zero migrations; the Java service never opens a database connection (`SPRING_DATASOURCE_URL` exists in prod compose but is unused by any code path).

3. **The transfer money path is broken at three points that matter.** (i) `postTransfer` sets `journalId = transferId` before the ledger call — the app's transfer ID is *identical* to the ledger journal ID, colliding two namespaces and making event/reconciliation correlation incoherent. (ii) When the ledger is unreachable, the transfer is honestly left `PENDING` in a **memory map with no reaper, no persistence, and no consumer** — it is permanently stuck and vanishes on restart. (iii) The `ledger_events` outbox, written transactionally by the ledger, has **no consumer anywhere in this repository** (verified by search for outbox/ledger_events/@Scheduled in core-api: zero hits).

4. **Authorization is the most dangerous verified defect class.** Agent cash-in/cash-out/float endpoints have **no authentication at all** — no session check, no role check, no signature. Checkout confirm/cancel/refund accept any authenticated session: any user can refund any checkout, and refunds flip an in-memory status without posting any ledger journal. Rail callbacks (`POST /v1/rails/{rail}/callbacks`) are unauthenticated and unverified — no signature, no timestamp, no replay protection. There is no RBAC enforcement of any kind: the role model in `docs/authorization.md` exists only on paper.

5. **The checkout journey posts no money movement.** Creating and confirming a checkout manipulates in-memory records only; the refund path changes status to `refunded` with no corresponding ledger journal. Any UI or test asserting "the buyer paid" is describing a fiction. This is the widest gap between web-client behavior and backend reality.

6. **Two verified trust-boundary leaks:** the OTP service logs the **plaintext OTP code to server logs** at issue time (deliverability stub), and the web client parses the access token as a JWT while the server issues opaque UUID tokens — the session identity silently degrades to `sub: "unknown"`. The first is a credential-exposure finding; the second is an API contract drift that will bite the moment real JWTs land.

7. **Detection and recovery are absent.** The reconciliation engine, scheduler, and alert sinks are implemented and tested as *library code* — `main.rs` never spawns the scheduler. There is no monitoring, no alerting, no metrics wiring, no transaction correlation story across services. The deploy pipeline builds and scans images competently, then the "Deploy to target" step is `echo`. Production Postgres runs with `sslmode=disable` and no staging environment exists.

8. **Test posture is strong where the money is, weak everywhere else.** Ledger: 12 lib tests green here, property + integration + concurrency suites in CI (DB suites **unverified in this environment**). Web: 68/68 green, typecheck and build clean. Core API: **red — 67 tests, 10 failures, 9 errors** on the current branch. Nothing tests the failure modes that matter for money: crash-after-commit, callback-after-timeout, duplicate callbacks, restart-replay. No load tests, no E2E, no chaos, no recovery tests exist.

9. **Bottom line:** a correct ledger wrapped in a non-durable, unauthenticated, unrecoverable service layer. The distance to "technically production-ready" is not polish — it is persistence, authorization, event flow, and operational control. §N and §M quantify and sequence it.

---

## B. Repository Inventory (verified, not asserted)

| Component | Technology (verified) | Current State | Evidence |
|---|---|---|---|
| Ledger | Rust crate `anbarr-ledger` (workspace), sqlx + Postgres, tonic gRPC, HMAC-SHA256 webhook signing; builder Rust 1.98 | ✅ Implemented: engine, holds, reversals/refunds, idempotency, balances, reconciliation lib, gRPC server, 5 migrations | `ledger/src/engine.rs` (1782 lines, read), `ledger/migrations/0001–0005`, `grpc.rs` auth interceptor |
| Core API | Java 21, Spring Boot 3.3.4, spring-security-crypto (BCrypt), BouncyCastle 1.78.1, grpc-java | 🔶 Prototype: 23 classes, 8 controllers, all state in-memory; test suite red (10F/9E) | `core-api/pom.xml`, store classes read, `mvn test` run in this audit |
| Web | React + TypeScript + Vite, Vitest, Node 22 builder, nginx-unprivileged 1.27 runtime | ✅ All journey screens implemented; 68/68 tests green; tokens memory-only; nginx sets HSTS/nosniff/frame-deny (no CSP) | `web/src/lib/session.ts`, `deploy/nginx.conf`, vitest run in this audit |
| Database | PostgreSQL 16 (compose, alpine) | ✅ for ledger schema (5 migrations, run at ledger startup); ⛔ for app schema (documentation only, no migrations, no Java connection) | `ledger/src/db.rs` `MIGRATOR`, `docker-compose.prod.yml` |
| Authentication | Java: opaque UUID access (15 min) + single-use rotating refresh (14 d), BCrypt passwords, Argon2 PINs w/ lockouts, OTP+TOTP MFA | 🔶 Logic implemented and partly good; 100% non-durable; OTP plaintext in logs; access token not a JWT | `AuthSessionStore.java`, `OtpService.java`, `TransactionPinStore.java` |
| MFA | TOTP (RFC 6238) + OTP fallback, enroll/activate/disable (disable OTP-gated) | 🔶 Implemented in-memory; survives nothing | `MfaStore.java`, `Totp.java`, `AuthController` |
| KYC | — | ⛔ Backend: nothing (no controller, no storage, no status machine). Web UI only | repo-wide `kyc` search: 0 Java hits |
| Payments/Rails | Sandbox provider (Rust lib, scenario engine + signed webhooks); rail callbacks stub | 🔶 Sandbox real-as-library; zero production rail HTTP clients; Orange Money adapter absent | `ledger/src/sandbox.rs`, `RailController.java` |
| Webhooks | Inbound provider: none secured. Outbound merchant: schema designed, dispatcher absent | ⛔ | search results §F-5 |
| Notifications | OTP delivery = server log line; no SMS/email provider | ⛔ | `OtpService.deliver` |
| CI/CD | GitHub Actions ×3 (ci.yml, deploy.yml, security-nightly.yml): fmt/clippy/tests/coverage/audit/gitleaks/Trivy/protected env | ✅ pipeline exists and is well-shaped; deploy step is a stub; no staging; no Java dep scanning | `.github/workflows/*` read |
| Infrastructure | docker-compose (dev) + docker-compose.prod.yml; 3 Dockerfiles | 🔶 Single-host topology; prod TLS terminates nowhere; migrations only via ledger boot | compose files read |
| Monitoring | Spring actuator (unauthenticated via nginx passthrough) | ⛔ No metrics/alerting/tracing wired anywhere | `nginx.conf`, no other hits |

---

## C. What Is Broken (verified defects)

| # | Defect | Evidence | Severity |
|---|---|---|---|
| C-1 | **Every Core API store is process memory.** Users, sessions, refresh tokens, PIN hashes, OTPs, MFA, rate limits, wallets, transfers, statements, checkouts, agent float: `ConcurrentHashMap` in every `*Store.java` and `LedgerWalletService.java`. | read of all store classes | CRITICAL |
| C-2 | **Transfer `journal_id` is set equal to the local `transferId`** before the ledger call; on ledger failure it stays that way. Two distinct ID namespaces are conflated; ledger events carry the ledger's real journal_id while the app reports its own — correlation for events/reconciliation is structurally broken. | `LedgerWalletService.postTransfer` lines ~150/178 | HIGH |
| C-3 | **`PENDING` transfers are stuck and mortal.** Unknown ledger outcome → PENDING in a map. No reaper, no persistence, no outbox consumer to resolve. Restart deletes them. | `postTransfer` catch block; no consumer/reaper found | CRITICAL |
| C-4 | **Agent endpoints are unauthenticated**: `POST /v1/agents/cash-in`, `/cash-out`, `GET /v1/agents/float` perform no session/role/signature check of any kind. | `AgentController.java` read | CRITICAL |
| C-5 | **Checkout confirm/cancel/refund accept any authenticated user** (no merchant binding, no buyer binding on confirm), and **refund posts no ledger journal** — the money never moves while the status says `refunded`. | `CheckoutController.java` read | CRITICAL |
| C-6 | **Rail callbacks unauthenticated**: no signature, timestamp, or replay protection; payload mutates only a status map today, but this is the designed provider entry point. | `RailController.java` read | HIGH |
| C-7 | **Plaintext OTPs written to server logs** at issue time (the delivery stub). | `OtpService.issue → deliver` | HIGH |
| C-8 | **Outbox consumer does not exist**; `ledger_events` accumulates unconsumed. | repo-wide search | CRITICAL |
| C-9 | **Reconciliation scheduler never started** — implemented + tested as a library, not spawned in `main.rs`/service layer. | `main.rs`, `service.rs`, `grpc.rs` greps | HIGH |
| C-10 | **Core API test suite is red**: 67 tests, 10 failures, 9 errors (BouncyCastle dep, events-mutation bug, seeded-PIN expectations) — on the branch that also carries ~50 uncommitted files. | `mvn test` in this audit | MEDIUM |
| C-11 | **Web/server token contract drift**: server issues opaque UUID access tokens; client parses them as JWTs; identity silently becomes `sub:"unknown"`. | `AuthSessionStore.Token.newToken` vs `web/src/lib/session.ts` | MEDIUM |
| C-12 | **Refresh rotation leaves stale access tokens indexed** in `accessTokensByUser` (only `revokeAllSessions` prunes) — leak-by-accumulation; `revokeAllSessions` on a long-lived user could also leave orphaned map entries for rotated tokens. | `AuthSessionStore.refreshSession` | LOW |
| C-13 | **Ledger outage fallback fabricates wallets** ("local fallback wallet" with zero balances in memory) and lets the flow continue — the API then serves phantom financial state. | `LedgerWalletService.createWallet` catch | HIGH |
| C-14 | **No high-value OTP step-up**: `POST /transfers` gates only on PIN token; `otp_required` exists in the designed schema but nothing in the controller implements thresholds. | `TransferController.java` | HIGH |
| C-15 | **Currency is free-text** on transfers/topups (`@NotBlank String currency`); no server-side whitelist (SLE/USD), no per-currency wallet consistency check. | `TransferController.TransferRequest` | MEDIUM |

## D. What Is Missing (required, nonexistent)

- **Persistence layer** for the entire app domain: no `app` schema migrations, no JPA/JDBC code, no DB connection in core-api. (GAP-001)
- **Authorization/RBAC enforcement**: no roles on users, no guards, no ownership middleware beyond ad-hoc `userOwnsWallet`. Customer/merchant/support/admin separation absent. (GAP-002)
- **Audit logging**: no table, no writes, no query path. (GAP-003)
- **KYC**: nothing server-side — no upload storage, no document records, no reviewer workflow, no status machine, no transaction gating by KYC tier. (GAP-004)
- **Fraud/velocity engine**: no limits checked anywhere in the money path. (GAP-005)
- **Merchant API-key authentication**: checkout creation has no merchant identity at all. (GAP-006)
- **Outbound merchant webhook dispatcher** with retries/dead-letter/HMAC. (GAP-007)
- **Real rail integration**: no HTTP client, no credentials handling, no request signing for any provider. Sandbox ≠ rail. (GAP-008)
- **Notifications**: no SMS/email provider; OTP delivery is a log line. Blocks password reset and MFA fallback in any real deployment. (GAP-009)
- **Monitoring/alerting/tracing**: actuator exposed and nothing else; "what happened to transaction X" is unanswerable across services. (GAP-010)
- **Security testing**: no SAST, no Java dependency scanning, no pen test, no independent assessment. (GAP-011)
- **Load testing, E2E tests, DR drills, backup/restore evidence** — none exist. (GAP-012/13)

## E. What Is Designed but Not Implemented (doc ≠ software)

- `docs/schema.md` §2 (`app` schema, ~25 tables incl. transfers, checkouts, webhook_deliveries, velocity_limits, fraud_rule_hits, kyc_documents, notifications) — SQL prose only.
- `docs/authorization.md` RBAC matrix — zero enforcement points.
- `docs/security-controls.md` §3 field-level encryption / key rotation; §4 audit events.
- `docs/fraud-risk.md` rules engine; `docs/kyc-aml.md` tier machine and screening.
- `docs/providers-webhooks.md` §2 outbound dispatch (retry/backoff/dead-letter designed; absent).
- `docs/authentication.md` high-value OTP step-up and passkeys-behind-flag.
- **Docs drift found (evidence of why audits can't trust markers):** `repo-scope.md` says the Java Core API is "⛔ not started" while `core-api/` contains 23 classes and 67 tests; `production-readiness.md` rows 1/2/7 still say auth/MFA/state-machine are "designed only" while a partial in-memory implementation exists (partly red). Both are stale in opposite directions.

---

## F. Security Findings (ranked)

1. **[CRITICAL] Unauthenticated money-adjacent endpoints** — agent cash-in/out/float (C-4). Anyone on the network can credit the (fictional) agent float and mint "completed" cash-in responses. Once these endpoints touch the ledger, they become direct unauthorized money movement.
2. **[CRITICAL] Horizontal authorization failures on checkouts** — any session confirms/cancels/refunds any checkout (C-5); refunds without ledger postings create attacker-visible "refunded" states for free.
3. **[CRITICAL] No RBAC / vertical authorization absent** — no role concept exists; nothing separates support from admin from customer (GAP-002).
4. **[HIGH] OTP plaintext in logs** (C-7) — log readers can defeat OTP, PIN-change, password-reset, and MFA-fallback.
5. **[HIGH] Unauthenticated rail callbacks** (C-6) — replay/spoof surface on the designed provider path.
6. **[HIGH] Phantom wallet fallback** (C-13) — ledger outage silently converts into fake financial state instead of a clean 5xx; trains the system to lie under failure.
7. **[MEDIUM] Opaque access tokens** (C-11) — fine for auth (stateful), but the drift breaks client identity and any future edge validation; also no `jti`/device binding.
8. **[MEDIUM] No CSP** on web; `X-Frame-Options`/nosniff/HSTS present. Token storage is memory-only (good). CSRF low-risk (Bearer headers, same-origin proxy) — verified rationale.
9. **[MEDIUM] Actuator proxied unauthenticated** (`/actuator/` passthrough with "strip at ingress" comment — a config-dependent exposure).
10. **[MEDIUM] Currency free-text; no amount ceilings; no velocity** (C-15 + GAP-005) — abuse/fraud surface.
11. **[LOW] Refresh-family token index leak** (C-12).
12. **[LOW] No staging environment** — prod config is only ever exercised in production itself.

**Verified-clean security items:** no hardcoded secrets found (pattern scan across src + workflows, test/example files excluded); gitleaks full-history in CI + nightly; ledger gRPC fails closed without token in non-dev; prod compose refuses missing secrets (`:?` expansion); prod images run Trivy-gated; GHCR immutable sha tags; protected `production` environment; branch protection documented (settings-side, unverifiable from repo).

---

## G. Financial-Correctness Findings

**What the ledger actually guarantees (verified in source):**
- Atomicity: journal + entries + hold mutation + outbox + snapshots in one tx; on any error the whole tx rolls back.
- Double-entry: `validate_spec` (Σdebits=Σcredits, positive legs) before insert; entries immutable, no UPDATE/DELETE path.
- Funds: `check_funds` derived from entries under row lock; only `rail_bridge` may go negative.
- Idempotency: DB unique `(scope,key)` backstop + `request_hash` mismatch rejection; replays return the stored response.
- Concurrency: canonical sorted lock order (deadlock-structurally-impossible), journal/hold row locks serialize reversals/refunds; child-guard prevents double-reversal/double-refund; refund-exceeds-principal guarded.
- Precision: BIGINT minor units everywhere; banker's-rounded fees; no floats.

**What the tests prove — and don't (§7 requirement):**
- Property tests prove the invariants above *as pure logic*; integration tests prove them against real Postgres (unverified in this environment — Docker unavailable; CI green is the standing evidence). Concurrency tests exist for parallel posting and same-key races.
- **Not proven anywhere:** crash-after-commit-during-response; callback delivered 10×; callback after timeout with a *different* amount; restart-replay of an app-level Idempotency-Key; two withdrawals racing when balances are derived *between* services; refund arriving post-settlement. The ledger's own backstop likely holds for same-key double posts (unique constraint), but no test demonstrates the recovery story — because there isn't one above the ledger.

**Broken correctness above the ledger:**
1. **Checkout/refund fiction** (C-5): statuses change; journals don't exist. Money is misallocated on paper only — but that paper is what merchants and support will act on.
2. **PENDING limbo** (C-3): unknown-outcome transfers have no resolution path; a user retrying with a *fresh* key after a timeout can double-spend their balance (the ledger funds-rule caps it at available funds, but two transfers = money moved twice with one intended).
3. **ID collision** (C-2): event consumers keyed on `journal_id` will match app transfer IDs that were never ledger journal IDs.
4. **Reconciliation designed but dormant** (C-9): drift is detectable in principle and detected by nothing in practice.
5. **Agent float in `AtomicLong`** (C-4): the "float" is a counter in one JVM; cash-in/out never touch the ledger or `rail_bridge`.

---

## H. Operational Findings

- **Deploy:** build/scan/push proven; "Deploy to target" is a placeholder `echo` (verified). Rollback strategy: none. Migration deployment: ledger runs its own on boot; core-api has none to run. No staging; `docker-compose.prod.yml` is "production-shaped," not production (its own comment).
- **Transport:** prod Postgres `sslmode=disable` (verified); TLS termination unspecified anywhere; gRPC between core-api and ledger is plaintext on the compose network with a shared static token.
- **Recovery:** app restart = total loss of user/session/transaction state (C-1). Outbox rows recover by design (durable, indexed `WHERE consumed_at IS NULL`) — once a consumer exists. Webhook retries recover from their table — once written. Stuck transfers: no tooling.
- **Backup/DR:** `docs/disaster-recovery.md` exists; no restore drill evidence, no RPO/RTO measurement, pgdata is a single compose volume.
- **Observability:** actuator only; no structured transaction correlation (`origin_session_id` exists in journals — good substrate, unused); OTP codes in logs (C-7); no alerts of any kind.

## I. Testing Gaps (where confidence is low)

| Suite | Status here | Covers | Does not cover |
|---|---|---|---|
| Ledger lib/property | ✅ 12 green (run) | invariants, funds rule, fees, hold edges | adversarial failure injection |
| Ledger DB integration/concurrency/grpc | ⛔ not runnable here (no Docker); green in CI | real-Postgres flows, parallelism, gRPC auth | crash-mid-tx, restart replay, callback storms |
| Sandbox provider | 🔶 6 pure green (run); 5 DB-backed blocked (Docker) | scenario matrix, webhook signing/dedup | — |
| Core API | 🔴 10F/9E (run) | login/MFA/OTP/PIN happy paths (when green) | durability (impossible by design today), concurrency, abuse |
| Web | ✅ 68/68 (run) | screen logic, validation, idempotent submit | E2E against a real backend (none exists) |
| Load / chaos / recovery / E2E | ⛔ | — | everything |

## J. Critical Production Blockers (technical only)

1. Persistence for the app domain (GAP-001) — without it nothing else counts.
2. Authorization enforcement + RBAC (GAP-002) and the unauthenticated endpoint set (C-4/C-5/C-6).
3. Outbox consumer + PENDING recovery (C-3/C-8).
4. Ledger-true checkout/refund posting (C-5) and journal-ID correlation (C-2).
5. Reconciliation scheduler running in the service (C-9) + alerting.
6. Notification delivery (GAP-009) — auth recovery and MFA fallback currently depend on a log file.
7. Real TLS/transport and a real deploy target (H).
8. Green, committed Core API test suite (C-10).

## K. Regulatory / Business Dependencies — **outside the authority of a code audit**

Licensing with the Bank of Sierra Leone / partner-bank escrow (A1); Orange Money/Afrimoney agreements (A10); sanctions-screening vendor and SAR/STR process (A4/A5/A7); data-protection review (A11/R4); card PSP (A9). These gate launch on the calendar, not the commit graph. The code-side technical dependencies on them are: rail adapter abstractions (now satisfied by the sandbox surface), KYC storage/review (GAP-004), and screening hooks in the money path (GAP-005).

---

## L. Dependency Graph (the order work must happen)

```text
Postgres (app schema) + migrations
   ↓
Persistent auth (users/sessions/PIN/OTP/MFA)          OTP delivery provider
   ↓                                                        ↓
Persistent transactions (transfers/checkouts/idempotency)
   ↓
Fixed journal-ID correlation (C-2)
   ↓
Outbox consumer ──→ Transaction state machine resolution (PENDING reaper)
   ↓                        ↓
Reconciliation scheduler → Alerts
   ↓
RBAC enforcement (roles, ownership middleware)  →  Audit logging (every mutating call)
   ↓
Merchant API keys → Checkout posting real journals → Outbound webhooks
   ↓
KYC pipeline (upload→review→tier gating) → Fraud/velocity engine (hooks in money path)
   ↓
Real rail adapter (credentials, signing, callbacks secured by C-6 fix)
   ↓
Observability (correlation IDs, metrics, alerts) → Load testing → DR drill
   ↓
External assurance (pen test, independent review)
```

## M. Recommended Execution Plan

**Phase 0 — Stabilization (days).** Fix the 19 red core-api tests; add the missing BouncyCastle runtime dep; resolve the events-mutation and seeded-PIN issues; commit/review the ~50 uncommitted files; correct `repo-scope.md` and `production-readiness.md` rows to match reality. *Exit: all three suites green in CI; branch merged.*

**Phase 1 — Persistence (1–2 wks).** Flyway migrations for `app` schema; Postgres-backed stores behind the existing store interfaces (they're already stateless-shaped for this swap); `SPRING_DATASOURCE_URL` actually consumed; wallet/transfer/check-out rows durable; kill the phantom-wallet fallback (fail closed with 5xx). *Exit: restart mid-flow loses nothing; two instances share state; integration tests prove restart-recovery.*

**Phase 2 — Core transaction platform (1–2 wks).** Outbox consumer (poll `ledger_events WHERE consumed_at IS NULL`, idempotent handlers); real journal IDs from ledger responses; PENDING reaper + replay-safe rail/ledger status resolution; spawn the reconciliation scheduler at boot; notification provider (SMS/email) for OTP. *Exit: an unknown-outcome transfer is resolved by machine, not by memory.*

**Phase 3 — Security controls (1–2 wks).** Role model + method guards on every endpoint; kill/lock agent endpoints behind auth; checkout bound to merchant keys + buyer session; refund posts real journals; audit-log writes on every mutating call; stop OTP logging (deliver via provider or don't log); JWT or documented opaque-token client fix; CSP; actuator locked down; currency/amount whitelists; OWASP dependency-check for Java in CI.

**Phase 4 — Financial operations (2–4 wks).** KYC pipeline (object storage, reviewer state machine, tier gating in the money path); velocity/fraud rule evaluation with `challenge_otp` step-up (implements the designed high-value threshold); outbound merchant webhook dispatcher (retries, dead-letter, HMAC); first real rail adapter behind the provider interface, using the sandbox's contract tests as the template.

**Phase 5 — Reliability (2–3 wks, parallelizable).** Structured logs with transaction correlation IDs; metrics + alerts (recon drift, unconsumed outbox age, webhook dead-letter, OTP failure spikes); load test to target TPS; backup restore drill; failure-mode tests from §G's "not proven" list; staging environment promoted to first-class.

**Phase 6 — External assurance (procurement-led).** Penetration test, independent security assessment, operational review — all gate items #22/#33.

## N. Production-Readiness Checklist

```text
[ ] Persistence                     — everything in-memory (C-1)
[ ] Database migrations             — ledger: ✅ 5 migrations; app schema: none
[ ] Persistent authentication       — ❌ memory
[ ] Persistent sessions             — ❌ memory
[ ] Transaction persistence         — ❌ memory
[ ] Outbox consumer                 — ❌ none
[ ] Transaction state machine       — partial, in-memory, unresolvable PENDING
[ ] Notifications                   — ❌ OTPs to log file
[ ] RBAC                            — ❌ no roles anywhere
[ ] Audit logging                   — ❌ none
[ ] KYC                             — ❌ backend absent
[ ] Fraud/velocity controls         — ❌ none
[ ] Merchant API authentication     — ❌ none
[ ] Merchant webhooks               — ❌ dispatcher absent
[ ] Real payment rail               — ❌ sandbox only
[ ] Reconciliation                  — 🔶 engine done; scheduler never started
[ ] Secrets management              — 🔶 good hygiene in CI/compose; no runtime secrets manager
[ ] Encryption                      — ❌ prod DB sslmode=disable; no field-level; no TLS termination defined
[ ] Monitoring                      — ❌ actuator only
[ ] Alerting                        — ❌ none
[ ] Backups                         — ❌ untested single volume
[ ] Restore drill                   — ❌ never run
[ ] Disaster recovery               — 🔶 documented, unproven
[ ] Load testing                    — ❌ none
[ ] E2E testing                     — ❌ one compose smoke test only
[ ] Security testing                — ❌ no SAST/DAST; Java dep scan missing
[ ] Penetration testing             — ❌
[ ] Independent security review     — ❌
[ ] Regulatory approvals            — ❌ REGULATORY_REVIEW_REQUIRED (§K — not a code item)
[ ] Rail agreements                 — ❌ not a code item
```

---

## §23. If ANBARR PAY were given real customer money tomorrow — the specific failure modes

**FM-1 · Crash or deploy erases every customer and transaction (money "inaccessible").**
Scenario: any restart — a deploy, an OOM, a host reboot — wipes users, sessions, wallets, transfers, checkouts.
Root cause: 100% in-memory stores (C-1).
Existing control: none.
Missing control: persistence (GAP-001).
Severity: CRITICAL. Detection: none (silent). Recovery: none — data is gone.
Remediation: Phase 1.

**FM-2 · Timeout-turned-retry double-spend (money duplicated).**
Scenario: ledger call times out → app honestly records PENDING → user retries with a fresh Idempotency-Key → two ledger journals post for one intent.
Root cause: no PENDING resolution path (C-3/C-8); retry generates a new key.
Existing control: ledger funds-rule caps total spend at available balance; ledger unique `(scope,key)` blocks same-key replay only.
Missing control: outbox consumer + status reconciliation + client key reuse on retry (web does reuse; the app-side timeout path doesn't wait for resolution).
Severity: CRITICAL. Detection: none today (recon scheduler dormant). Recovery: manual ledger forensics.
Remediation: Phase 2 (consumer + reaper), then spawn reconciliation with alerts.

**FM-3 · "Refunded" without money movement (money misallocated).**
Scenario: any authenticated caller hits `POST /checkouts/{id}/refund`; status flips to `refunded`; no journal posts; buyer never credited; merchant support acts on the phantom status.
Root cause: C-5.
Existing control: none.
Missing control: ledger posting + authorization on refund.
Severity: CRITICAL. Detection: recon drift (designed, not running). Recovery: manual reversal journals.
Remediation: Phase 3.

**FM-4 · Unauthorized financial activity via unauthenticated endpoints (money moved without authorization).**
Scenario: anyone with network access calls `/v1/agents/cash-in` or confirms/refunds any checkout; once these endpoints write to the ledger, that's direct unauthorized movement.
Root cause: C-4/C-5.
Existing control: none.
Missing control: authentication + RBAC + endpoint hardening.
Severity: CRITICAL. Detection: none. Recovery: n/a — prevention only.
Remediation: Phase 3 (highest priority single item after persistence).

**FM-5 · Account takeover through log-disclosed OTPs (unauthorized transfers).**
Scenario: operator or attacker with log access reads OTP codes → completes password reset / MFA fallback / PIN change → drains wallets with valid sessions and correct PINs.
Root cause: C-7.
Existing control: OTP TTL + attempt limits (real, but irrelevant once the code is readable).
Missing control: real delivery provider; log scrubbing.
Severity: HIGH. Detection: none. Recovery: session revocation exists (works — in-memory).
Remediation: Phase 1/3.

**FM-6 · Spoofed rail callbacks (inconsistent states / future unauthorized releases).**
Scenario: forged `POST /v1/rails/{rail}/callbacks` marks fabricated rail status; as callbacks gain state power (designed), they flip transactions and could trigger hold releases.
Root cause: C-6.
Existing control: none on this endpoint.
Missing control: HMAC signature + timestamp + replay cache (the pattern already exists in `ledger/src/sandbox.rs` — reuse it).
Severity: HIGH (today), CRITICAL (once callbacks drive state). Detection: none. Recovery: reconciliation.
Remediation: Phase 2/4.

**FM-7 · Phantom wallets under ledger outage (balance inconsistency).**
Scenario: ledger briefly down → registrations create fallback zero-balance wallets in memory → user "has" a wallet the ledger has never heard of → subsequent behavior diverges per instance.
Root cause: C-13.
Existing control: none.
Missing control: fail-closed 5xx.
Severity: HIGH. Detection: none. Recovery: restart (ironically).
Remediation: Phase 1 (dies naturally with persistence).

**FM-8 · Journal-ID collision corrupts event/recon correlation (reconciliation failure).**
Scenario: every failed-ledger transfer reports a `journal_id` that is not a ledger journal ID; consumers and reconciliation match on garbage.
Root cause: C-2.
Existing control: none.
Missing control: use the ledger's returned journal id; local transfer id stays a distinct column.
Severity: HIGH. Detection: recon (not running). Recovery: n/a.
Remediation: Phase 2.

---

*Assessment stops here. No code was modified during this audit. Findings C-1–C-15 and GAP-001–013 are actionable immediately; §M Phase 0 is the recommended next commit.*

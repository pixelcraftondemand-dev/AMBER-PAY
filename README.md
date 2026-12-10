> [!IMPORTANT]
> This repository contains the Rust ledger service, a partial Java Core API, and the React web client. The Core API now implements selected endpoints and database-backed user registration, but several stores remain in-memory and provider integrations and webhook dispatch are not complete. The stack is not production-ready; see [docs/repo-scope.md](docs/repo-scope.md) and the [production-readiness audit](docs/audit/2026-09-19-production-readiness-audit.md).

# Anbarr Pay — Ledger Service, Core API, and Web Client

The double-entry ledger engine for **ANBARR PAY** (Sierra Leone; SLE primary, USD
secondary) is the correctness-critical money path:
journal posting, holds, idempotency, derived balances, fee math, and rail
reconciliation. Only this service ever writes to the ledger tables — enforced
with separate database roles, not convention.

See [docs/repo-scope.md](docs/repo-scope.md) for the current implemented vs designed vs not started status, and [docs/README.md](docs/README.md) for the design-index.

> **Conventions (PixelCraft Engineering Standards):** every Rust change must
> pass `cargo fmt --check` and `cargo clippy -- -D warnings`; correctness
> logic targets **85%+ coverage**; every PR must pass CI and get one review
> before merging to `main` (branch protection is configured in GitHub Settings
> — see [Branch protection](#branch-protection)).

---

## Repository layout

```
Cargo.toml                workspace root
ledger/                   the anbarr-ledger crate
  src/engine.rs           posting engine: journals, holds, reversals/refunds, idempotency, funds rule
  src/balances.rs         derived balances (available / held / total), snapshots, audit
  src/money.rs            integer minor units, banker's-rounding fee math
  src/reconcile.rs        pure rail reconciliation + scheduler + alert sinks
  src/types.rs            domain types (sum types, no illegal states)
  migrations/             sqlx migrations (schema is version-controlled)
  tests/                  integration tests (real Postgres) + property tests
core-api/                 Java / Spring Boot API (partial implementation)
web/                      React (TypeScript, Vite) SPA — the thin view layer
docs/                     architecture, API surface, and schema proposals
.github/workflows/        CI + nightly security pipelines
```

Design and API proposals live in [`docs/architecture.md`](docs/architecture.md),
[`docs/api.md`](docs/api.md), and [`docs/schema.md`](docs/schema.md). The
full set of AnbarrPay checklist deliverables (threat model, state machine,
authentication, RBAC, security controls, fraud, KYC/AML, providers/webhooks,
DR, testing, UX/click-by-click, production-readiness gate) is indexed in
[`docs/README.md`](docs/README.md). The frontend is a **React (TypeScript,
Vite) SPA** — see `docs/architecture.md` "Frontend client" and
`docs/ux-flows.md`.

## Prerequisites

- Rust (stable toolchain)
- Docker (for the local dev Postgres used by integration tests)

## Quick start

```bash
# 1. Start the dev database (postgres:16, host port 5433)
docker compose up -d

# 2. Run the whole test suite (unit, property, and integration tests)
cargo test
```

The tests use `postgres://anbarr:anbarr_dev@localhost:5433/anbarr` by default;
override with `DATABASE_URL` (see below). Each test binary runs in its own
Postgres **schema** (`test_<binary>` via `search_path`), so the parallel
binaries never step on each other's shared singleton accounts
(`ledger/tests/common/mod.rs`).

## Web client (React)

```bash
cd web
npm install
npm run dev        # dev server on :5173, proxies /v1 to the Core API
npm run build      # production bundle (dist/)
```

The SPA is a thin view layer only (no financial logic, no secrets) — see
`docs/architecture.md` "Frontend client" and `docs/ux-flows.md`.

## Environment variables

| Variable      | Required | Default (dev)                                                        | Description                                  |
| ------------- | -------- | -------------------------------------------------------------------- | -------------------------------------------- |
| `DATABASE_URL`| dev-only | `postgres://anbarr:anbarr_dev@localhost:5433/anbarr?sslmode=disable`    | Postgres connection string (migrations + tests). In CI this points at the disposable `postgres:16` service container. |

Placeholders only — no real credentials are ever committed. Production
credentials arrive via the deployment platform (AWS Secrets Manager / SSM) when
the service deploys. Future env vars (gRPC bind address, log level, rail
credentials) will be documented here as the gRPC server lands.

## Running tests and coverage locally

```bash
cargo fmt --check                      # formatting gate (CI + pre-commit)
cargo clippy --all-targets -- -D warnings   # lint gate, warnings are errors
cargo test --lib --test properties     # unit + property tests (no DB needed)
cargo test --tests                     # integration tests (needs: docker compose up -d)
cargo test                             # everything

# Coverage (PixelCraft bar: 85%+ on ledger/transaction/balance logic):
rustup component add llvm-tools-preview
cargo install cargo-llvm-cov --locked
cargo llvm-cov --all-targets --lcov --output-path lcov.info
python3 .github/scripts/check_core_coverage.py lcov.info
```

The core-module bar is enforced in CI for `engine.rs`, `balances.rs`,
`money.rs`, and `reconcile.rs` (85%+, per the standards); the whole crate has a
global 80% floor. Add tests for new code going forward rather than backfilling
retroactively.

## Pre-commit hooks

```bash
pip install pre-commit
pre-commit install
```

Hooks run `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`,
and the quick unit/property test suite before every commit. Integration tests
need a database, so they run in CI instead of the hook.

## CI/CD

GitHub Actions, two workflows (see [docs/ci-cd.md](docs/ci-cd.md) for the full
pipeline reference):

**`ci.yml`** — every push/PR, staged to fail fast, all jobs read-only:

1. **fmt check** → 2. **clippy** (warnings as errors) → 3. **ledger tests**
   (unit + property, then integration against a disposable `postgres:16`
   service container — the Rust equivalent of Testcontainers) → 4. **core-api
   tests** (`mvn test`, Java 21) → 5. **web tests** (typecheck, vitest,
   production build) → 6. **release build** (`--locked`) → 7. **Docker build
   validation** (all three images, no push) → 8. **coverage** (core modules
   ≥ 85%, whole crate ≥ 80%) → 9. **cargo audit** (fails on High/Critical
   CVEs, per `.cargo/audit.toml`) → 10. **gitleaks** full-history secret scan.
   On pushes to `main` a **compose smoke test** boots the full stack and
   round-trips register + login (and re-runs after each Deploy).

**`deploy.yml`** — `main` and `v*` tags only: build the three images (ledger,
core-api, web) → push to GHCR with immutable `sha-<short>`/semver tags →
**Trivy scan** (HIGH/CRITICAL blocks the deploy) → deploy through the
protected **`production` environment** (optional manual approval), which
renders `docker-compose.prod.yml` + secrets. `security-nightly.yml` re-runs
audit + secret scans daily so new advisories surface with no code changes.

Cargo, Maven, and npm dependencies are cached between runs to keep the
pipeline fast.

### Branch protection

Enabled in the GitHub repository settings (not enforceable from this repo):
- No direct pushes to `main`; all changes land via pull request.
- Required status checks: `lint`, `test-ledger`, `test-core-api`, `test-web`,
  `build-ledger`, `docker-validate`, `coverage`, `security`.
- At least **1 approving review** required before merge.

## Security

- **Dependency audit:** `cargo audit` on every PR and nightly; the build fails
  on **High/Critical** CVEs (lower severities are warnings).
- **Secret scanning:** `gitleaks` scans full git history on every push and
  nightly. `.env` files are gitignored; never commit real credentials.

## Architecture note — the double-entry model

- **Immutable entries, derived balances.** No stored balances anywhere:
  `available`/`held`/`total` are summed from immutable `entries` (and open
  `holds`) under account row locks. `wallet_snapshots` is a read-model rebuilt
  from the same source, and a nightly audit job verifies
  snapshot == recomputation (drift = alert).
- **Journals balance by construction.** Every journal has ≥ 2 legs with equal
  debit/credit totals (`validate_spec`), and the engine rejects any posting
  that would drive an account negative (`check_funds`) — both pure functions,
  pinned by property tests in `ledger/tests/properties.rs`. The only explicit
  overdraft is the `rail_bridge` clearing account, monitored by
  reconciliation instead.
- **Single writer, pessimistic locks.** The engine locks `accounts` rows in
  canonical (sorted) order inside one transaction per journal, so concurrent
  operations serialize and deadlocks are structurally impossible.
- **Idempotency everywhere.** Unique `(scope, idempotency_key)` on `journals`
  is the hard backstop; the engine replays the stored response for retries.
- **Holds are real entries.** A hold posts a journal (wallet → escrow);
  capture/release/expiry post the reverse, so the audit trail sees everything.
- **Atomic outbox.** Each journal writes its `ledger_events` row in the same
  transaction, giving downstream consumers exactly-once delivery.
- **All amounts are integers** (`BIGINT` minor units); floats are banned. Fees
  round with banker's rounding (`round_fee`).

See `docs/architecture.md` for the full proposal (service topology, data
ownership, holds lifecycle, reconciliation, design flags).

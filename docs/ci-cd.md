# ANBARR PAY — CI/CD Pipeline

Industry-standard pipeline for a polyglot fintech repo: Rust ledger (money
correctness), Java core-api (product surface), React web client. Two
workflows, both least-privilege:

- **`ci.yml`** — every push/PR. Correctness gates only; no pushes anywhere.
- **`deploy.yml`** — `main` pushes and `v*` tags. Builds versioned images,
  scans them, ships via a protected environment.

## CI (`ci.yml`)

| Job | What it does | Gate |
|---|---|---|
| `lint` | `cargo fmt --check`, `cargo clippy -D warnings` | style + lints |
| `test-ledger` | `cargo check`, unit + property tests, integration tests vs real Postgres, production-readiness drift | all tests green |
| `test-core-api` | `mvn test` (Java 21, cached) | 33 tests green |
| `test-web` | `tsc --noEmit`, `vitest run`, production build | types + tests + build |
| `build-ledger` | `cargo build --release --locked` | links in release mode |
| `docker-validate` | builds all three Dockerfiles (no push) | images build on every PR |
| `coverage` | `cargo llvm-cov` with line-coverage floor + core-module bar (≥85%) | coverage regressions |
| `security` | `cargo audit` (High/Critical), gitleaks full-history scan | no known CVEs / leaked secrets |
| `smoke-test` | builds all three images, boots `docker-compose.prod.yml` with `--wait`, then probes `web /healthz`, `core-api /actuator/health` through nginx, and does a real register + login round-trip | stack actually serves traffic (pushes to main + after Deploy via `workflow_run`) |

Design notes:

- **Fail fast, pay late**: lint first (seconds), then tests, then release
  build and containers. Every job is independently re-runnable.
- **Real dependencies**: ledger integration tests run against a disposable
  `postgres:16` service container — the same engine as production.
- **Concurrency guard**: one run per ref; superseded pushes cancel in place.
- **Least privilege**: top-level `permissions: contents: read`; only the
  deploy workflow requests `packages: write`.
- **Locked builds**: `--locked` and `npm ci` fail on lockfile drift.

## CD (`deploy.yml`)

```
push main / tag v* ──▶ build-push ──▶ trivy scan ──▶ deploy-prod
                        (GHCR)        (HIGH/CRIT = fail)  (environment: production)
```

1. **build-push** — three multi-stage images to GHCR, tagged `sha-<short>`
   (main) or semver (tags), plus a rolling `main` tag. GHA layer caching.
2. **scan** — Trivy over every image; **HIGH/CRITICAL, ignore-unfixed fails
   the deploy**. Nothing vulnerable reaches the environment.
3. **deploy-prod** — protected `production` GitHub Environment (optional
   manual approval), renders `docker-compose.prod.yml` + `.env` from
   environment **secrets** (never repo variables), uploads a deploy bundle.

### Deployment contract

`docker-compose.prod.yml` is the reference topology:
`web (nginx, :80) → core-api (:8080) → ledger (:50051) → postgres (:5432)`.

Required environment secrets: `POSTGRES_USER`, `POSTGRES_PASSWORD`,
`LEDGER_GRPC_TOKEN` (the ledger **fails closed** without it — `APP_ENV` is
never set in prod). The bundle is wired to a target (SSH/kubectl) in
`deploy-prod`; image tags pin the exact build that was scanned.

### Images

| Dockerfile | Stage 1 | Stage 2 |
|---|---|---|
| `Dockerfile.ledger` | `rust:1.83-slim`, cached deps, embedded migrations | `debian:bookworm-slim`, non-root uid 10001 |
| `Dockerfile.core-api` | `maven:3.9-temurin-21` (OS-portable protoc via os-maven-plugin) | `eclipse-temurin:21-jre`, non-root uid 10002 |
| `Dockerfile.web` | `node:22-alpine`, `npm ci` + vite build | `nginx-unprivileged:1.27-alpine` (uid 101), nginx also reverse-proxies `/v1` → core-api |

## Local verification

```bash
mvn -f core-api/pom.xml test                          # core-api tests
cargo test -p anbarr-ledger                           # ledger tests (needs Postgres)
docker compose -f docker-compose.prod.yml config      # validate deploy file
docker build -f Dockerfile.ledger -t anbarr-ledger .  # any/all images
```

# Repository Scope

Status legend: ✅ implemented + verified · 🔶 partial or designed but incomplete · ⛔ not started

| Area | Status | Notes |
|---|---|---|
| Ledger service (Rust) | ✅ | Core accounting engine, holds, idempotency, balances, fee math, reconciliation, gRPC server, tests |
| Core API service (Java / Spring Boot) | 🔶 partial | `core-api/` contains controllers, auth flows, transaction handling, rail callback verification, and a PostgreSQL migration. This is an evolving implementation, not a production-ready service. |
| Core API persistence | 🔶 partial | User records and selected records use JDBC/PostgreSQL; several stores and workflow states remain in-memory and are lost on restart. |
| Authentication and sessions | 🔶 partial | Registration/login and selected MFA/session flows exist; persistence, recovery, and production hardening remain incomplete. See the production-readiness audit. |
| KYC, fraud, and risk | 🔶 partial / designed | Some KYC fields and flows exist; full verification, fraud rules, and operational workflows remain incomplete. |
| Provider integrations / rails | 🔶 partial | Callback endpoints and signature verification exist; live provider adapters and end-to-end reconciliation remain incomplete. |
| Webhook dispatch / outbox consumers | 🔶 designed | Architecture and ledger outbox exist; Core API delivery workers, retries, and operations are not complete. |
| Web client SPA | ✅ (thin view layer) | Vite + React screens call the Core API contract. Some journeys depend on endpoints and backend workflows that are not implemented yet. |
| Production deployment with working end-to-end flows | ⛔ | Deployment configuration exists, but production readiness and complete real-money flows have not been established. |

## Important note

The Core API is now part of this repository, but remains partial. Treat feature presence as distinct from production readiness: inspect the implementation, tests, and [production-readiness audit](audit/2026-09-19-production-readiness-audit.md) before relying on a flow.

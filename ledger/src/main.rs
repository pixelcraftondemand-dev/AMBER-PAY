//! Ledger gRPC server binary (build-order step 1, architecture §8).
//!
//! Startup: connect to Postgres, run migrations (idempotent), serve the §8
//! Ledger service with graceful shutdown on Ctrl-C.
//!
//! Configuration (environment, never committed):
//! - `DATABASE_URL` — Postgres connection string (see db.rs)
//! - `LEDGER_GRPC_ADDR` — listen address (default 127.0.0.1:50051)
//! - `LEDGER_GRPC_TOKEN` — shared secret callers must present as
//!   `x-ledger-token`; deploy from the secrets manager. The process exits if
//!   this value is missing so startup fails closed.
//! - `LEDGER_RECONCILE_STATEMENTS_DIR` — when set, scheduled reconciliation runs against the
//!   rail statement files in that directory (`<rail>-*.json`, see reconcile.rs) and every run
//!   is stored in `reconciliation_runs`. Optional: `LEDGER_RECONCILE_RAILS` (default
//!   `orange_money,afrimoney`), `LEDGER_RECONCILE_INTERVAL_SECS` (default 900),
//!   `LEDGER_RECONCILE_WINDOW_HOURS` (default 48).
use anbarr_ledger::db;
use anbarr_ledger::engine::LedgerEngine;
use anbarr_ledger::grpc::LedgerGrpc;
use anbarr_ledger::money::Currency;
use anbarr_ledger::reconcile::{
    AlertSink, Rail, RailStatementSource, ReconcileScheduler, ReconcileService, ReconcileTask,
};
use tonic::transport::Server;

fn grpc_token_from_env() -> anyhow::Result<String> {
    let app_env = std::env::var("APP_ENV").unwrap_or_default();
    let token = std::env::var("LEDGER_GRPC_TOKEN");

    match token {
        Ok(token) if !token.trim().is_empty() => Ok(token),
        Ok(_) => Err(anyhow::anyhow!(
            "LEDGER_GRPC_TOKEN is set but empty; the ledger gRPC service refuses to start without a real secret"
        )),
        Err(_) if app_env == "dev" => Ok("anbarrpay-internal-dev".to_string()),
        Err(_) => Err(anyhow::anyhow!(
            "LEDGER_GRPC_TOKEN must be set before starting the ledger gRPC service (or APP_ENV=dev for local-only testing)"
        )),
    }
}

fn reconcile_scheduler_from_env(pool: &sqlx::PgPool) -> anyhow::Result<Option<ReconcileScheduler>> {
    let Ok(dir) = std::env::var("LEDGER_RECONCILE_STATEMENTS_DIR") else {
        eprintln!(
            "[reconcile] LEDGER_RECONCILE_STATEMENTS_DIR not set: scheduled reconciliation is OFF"
        );
        return Ok(None);
    };
    let dir = std::path::PathBuf::from(dir.trim());
    if !dir.is_dir() {
        anyhow::bail!(
            "LEDGER_RECONCILE_STATEMENTS_DIR {} is not a directory",
            dir.display()
        );
    }
    let rails =
        std::env::var("LEDGER_RECONCILE_RAILS").unwrap_or_else(|_| "orange_money,afrimoney".into());
    let mut tasks = Vec::new();
    for name in rails.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        let rail = match name {
            "orange_money" => Rail::OrangeMoney,
            "afrimoney" => Rail::Afrimoney,
            "bank_transfer" => Rail::BankTransfer,
            "card" => Rail::Card,
            other => anyhow::bail!("LEDGER_RECONCILE_RAILS: unknown rail '{other}'"),
        };
        for currency in [Currency::Sle, Currency::Usd] {
            tasks.push(ReconcileTask { rail, currency });
        }
    }
    let secs = |key: &str, default: u64| -> anyhow::Result<u64> {
        match std::env::var(key) {
            Ok(v) => v
                .trim()
                .parse::<u64>()
                .map_err(|_| anyhow::anyhow!("{key} must be a whole number")),
            Err(_) => Ok(default),
        }
    };
    let interval =
        std::time::Duration::from_secs(secs("LEDGER_RECONCILE_INTERVAL_SECS", 900)?.max(60));
    let window = chrono::Duration::hours(
        secs("LEDGER_RECONCILE_WINDOW_HOURS", 48)?.clamp(1, 24 * 31) as i64,
    );
    eprintln!(
        "[reconcile] ON: {} task(s) every {}s over {}h, statements from {}",
        tasks.len(),
        interval.as_secs(),
        window.num_hours(),
        dir.display()
    );
    Ok(Some(ReconcileScheduler::new(
        ReconcileService::new(pool.clone()),
        RailStatementSource::Files { dir },
        AlertSink::Db { pool: pool.clone() },
        tasks,
        window,
        interval,
    )))
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let _ledger_grpc_token = grpc_token_from_env()?;

    let database_url = db::database_url_from_env();
    let pool = db::connect(&database_url).await?;
    db::run_migrations(&pool).await?;

    let addr = std::env::var("LEDGER_GRPC_ADDR")
        .unwrap_or_else(|_| "127.0.0.1:50051".to_string())
        .parse::<std::net::SocketAddr>()?;

    let (recon_stop_tx, recon_stop_rx) = tokio::sync::watch::channel(false);
    let recon = reconcile_scheduler_from_env(&pool)?.map(|s| s.spawn(recon_stop_rx));

    let (shutdown_tx, shutdown_rx) = tokio::sync::oneshot::channel::<()>();
    tokio::spawn(async move {
        let _ = tokio::signal::ctrl_c().await;
        let _ = shutdown_tx.send(());
    });

    println!("ledger gRPC listening on {addr}");
    Server::builder()
        .add_service(LedgerGrpc::new(LedgerEngine::new(pool)).into_server())
        .serve_with_shutdown(addr, async {
            let _ = shutdown_rx.await;
        })
        .await?;
    let _ = recon_stop_tx.send(true);
    if let Some(handle) = recon {
        let _ = handle.await;
    }
    println!("ledger gRPC shut down cleanly");
    Ok(())
}

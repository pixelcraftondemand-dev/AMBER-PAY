mod common;

use axum::http::StatusCode;
use common::{create_funded_wallet, harness, new_caller, request_json, request_json_with_headers};
use serde_json::json;

async fn setup_merchant(h: &common::TestHarness) -> (String, String) {
    let (_, owner_token) = new_caller(&h.app, "Merchant Owner").await;
    let (status, merchant) = request_json(
        &h.app,
        "POST",
        "/v1/merchants",
        Some(&owner_token),
        Some(json!({"name": "Freetown Market"})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{merchant}");
    let merchant_id = merchant["id"].as_str().unwrap();

    let (status, key) = request_json(
        &h.app,
        "POST",
        &format!("/v1/merchants/{merchant_id}/api-keys"),
        Some(&owner_token),
        Some(json!({
            "environment": "sandbox",
            "scopes": ["checkouts:write", "checkouts:read", "refunds:write"]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{key}");
    (
        key["key"].as_str().unwrap().to_string(),
        merchant_id.to_string(),
    )
}

async fn setup_buyer(h: &common::TestHarness) -> (String, String) {
    let (email, token) = new_caller(&h.app, "Checkout Buyer").await;
    let wallet =
        create_funded_wallet(&h.ledger_pool, anbarr_ledger::money::Currency::Sle, 500_000).await;
    let (status, body) = request_json(
        &h.app,
        "POST",
        "/v1/wallets",
        Some(&token),
        Some(json!({"account_id": wallet, "label": "Main", "primary": true})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    (email, token)
}

async fn pin_token(h: &common::TestHarness, token: &str) -> String {
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/pin/set",
        Some(token),
        Some(json!({"pin": "482913"})),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (status, body) = request_json(
        &h.app,
        "POST",
        "/v1/auth/pin/verify",
        Some(token),
        Some(json!({"pin": "482913"})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    body["pin_token"].as_str().unwrap().to_string()
}

#[tokio::test]
async fn wallet_checkout_hold_capture_refund_end_to_end() {
    let h = harness("checkout_success").await;
    let (api_key, _) = setup_merchant(&h).await;
    let (buyer_email, buyer_token) = setup_buyer(&h).await;

    let (status, checkout) = request_json_with_headers(
        &h.app,
        "POST",
        "/v1/checkouts",
        None,
        Some(json!({
            "amount_minor": 120_000,
            "currency": "SLE",
            "payment_method": "wallet",
            "buyer": {"email": buyer_email},
            "payment_code": "MARKET-CHECKOUT",
            "return_url": "https://market.example.test/return",
            "metadata": {"order_id": "ord-123"}
        })),
        &[("x-api-key", &api_key), ("idempotency-key", "checkout-100")],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{checkout}");
    assert_eq!(checkout["status"], "processing");
    let checkout_id = checkout["id"].as_str().unwrap();

    let (_, wallets) = request_json(&h.app, "GET", "/v1/wallets", Some(&buyer_token), None).await;
    assert_eq!(wallets[0]["available_minor"], 380_000);
    assert_eq!(wallets[0]["held_minor"], 120_000);

    let pin_token = pin_token(&h, &buyer_token).await;
    let (status, confirmed) = request_json_with_headers(
        &h.app,
        "POST",
        &format!("/v1/checkouts/{checkout_id}/confirm"),
        Some(&buyer_token),
        Some(json!({})),
        &[
            ("pin-token", &pin_token),
            ("idempotency-key", "confirm-100"),
        ],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{confirmed}");
    assert_eq!(confirmed["status"], "succeeded");
    assert!(confirmed["journal_id"].is_string());

    let (_, wallets) = request_json(&h.app, "GET", "/v1/wallets", Some(&buyer_token), None).await;
    assert_eq!(wallets[0]["available_minor"], 380_000);
    assert_eq!(wallets[0]["held_minor"], 0);

    let (status, refunded) = request_json_with_headers(
        &h.app,
        "POST",
        &format!("/v1/checkouts/{checkout_id}/refund"),
        None,
        Some(json!({"amount_minor": 40_000})),
        &[("x-api-key", &api_key), ("idempotency-key", "refund-100")],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{refunded}");
    assert_eq!(refunded["status"], "succeeded");

    let (status, refunded_again) = request_json_with_headers(
        &h.app,
        "POST",
        &format!("/v1/checkouts/{checkout_id}/refund"),
        None,
        Some(json!({"amount_minor": 80_000})),
        &[("x-api-key", &api_key), ("idempotency-key", "refund-101")],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{refunded_again}");
    assert_eq!(refunded_again["status"], "refunded");
}

#[tokio::test]
async fn checkout_foreign_buyer_cannot_confirm() {
    let h = harness("checkout_foreign").await;
    let (api_key, _) = setup_merchant(&h).await;
    let (buyer_email, _) = setup_buyer(&h).await;
    let (_, foreign_token) = new_caller(&h.app, "Foreign Buyer").await;

    let (status, checkout) = request_json_with_headers(
        &h.app,
        "POST",
        "/v1/checkouts",
        None,
        Some(json!({
            "amount_minor": 20_000,
            "currency": "SLE",
            "payment_method": "wallet",
            "buyer": {"email": buyer_email}
        })),
        &[
            ("x-api-key", &api_key),
            ("idempotency-key", "checkout-foreign"),
        ],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{checkout}");
    let checkout_id = checkout["id"].as_str().unwrap();

    let pin_token = pin_token(&h, &foreign_token).await;
    let (status, _) = request_json_with_headers(
        &h.app,
        "POST",
        &format!("/v1/checkouts/{checkout_id}/confirm"),
        Some(&foreign_token),
        Some(json!({})),
        &[
            ("pin-token", &pin_token),
            ("idempotency-key", "foreign-confirm"),
        ],
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn checkout_cancel_releases_the_hold_and_replays_safely() {
    let h = harness("checkout_cancel").await;
    let (api_key, _) = setup_merchant(&h).await;
    let (buyer_email, buyer_token) = setup_buyer(&h).await;

    let (status, checkout) = request_json_with_headers(
        &h.app,
        "POST",
        "/v1/checkouts",
        None,
        Some(json!({
            "amount_minor": 25_000,
            "currency": "SLE",
            "payment_method": "wallet",
            "buyer": {"email": buyer_email}
        })),
        &[
            ("x-api-key", &api_key),
            ("idempotency-key", "checkout-cancel"),
        ],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{checkout}");
    let checkout_id = checkout["id"].as_str().unwrap();

    let (status, cancelled) = request_json_with_headers(
        &h.app,
        "POST",
        &format!("/v1/checkouts/{checkout_id}/cancel"),
        None,
        Some(json!({})),
        &[("x-api-key", &api_key), ("idempotency-key", "cancel-1")],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{cancelled}");
    assert_eq!(cancelled["status"], "cancelled");

    let (_, wallets) = request_json(&h.app, "GET", "/v1/wallets", Some(&buyer_token), None).await;
    assert_eq!(wallets[0]["available_minor"], 500_000);
    assert_eq!(wallets[0]["held_minor"], 0);

    let (status, replay) = request_json_with_headers(
        &h.app,
        "POST",
        &format!("/v1/checkouts/{checkout_id}/cancel"),
        None,
        Some(json!({})),
        &[("x-api-key", &api_key), ("idempotency-key", "cancel-2")],
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{replay}");
    assert_eq!(replay["status"], "cancelled");
}

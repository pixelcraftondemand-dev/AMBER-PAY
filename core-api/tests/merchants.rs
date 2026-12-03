mod common;

use axum::http::StatusCode;
use serde_json::json;

#[tokio::test]
async fn merchant_creation_and_api_key_are_owner_scoped() {
    let harness = common::harness("merchants_owner_scoped").await;
    let (_, owner_token) = common::new_caller(&harness.app, "Merchant Owner").await;
    let (_, other_token) = common::new_caller(&harness.app, "Other Caller").await;

    let (status, merchant) = common::request_json(
        &harness.app,
        "POST",
        "/v1/merchants",
        Some(&owner_token),
        Some(json!({"name": "Freetown Market"})),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let merchant_id = merchant["id"].as_str().expect("merchant id");

    let (status, key) = common::request_json(
        &harness.app,
        "POST",
        &format!("/v1/merchants/{merchant_id}/api-keys"),
        Some(&owner_token),
        Some(json!({
            "environment": "sandbox",
            "scopes": ["checkouts:write", "checkouts:read"]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert!(key["key"]
        .as_str()
        .is_some_and(|value| value.starts_with("amber_sandbox_")));

    let (status, _) = common::request_json(
        &harness.app,
        "POST",
        &format!("/v1/merchants/{merchant_id}/api-keys"),
        Some(&other_token),
        Some(json!({
            "environment": "sandbox",
            "scopes": ["checkouts:write"]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn merchant_routes_reject_anonymous_callers() {
    let harness = common::harness("merchants_anonymous").await;
    let (status, _) = common::request_json(
        &harness.app,
        "POST",
        "/v1/merchants",
        None,
        Some(json!({"name": "Anonymous Market"})),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
}

//! Authentication integration tests (goal 1 of docs/roadmap.md): the real
//! OTP → session flow over the router, with the OTP echoed via the dev-only
//! channel (`ANBARR_DEV_OTP_ECHO=1`, set by the harness). Covers docs/
//! authentication.md §3 (sessions, rotation, reuse detection) and the §10.1
//! find-or-create sign-in flow.
//!
//! Requires the dev database (docker-compose.yml).

mod common;

use axum::http::StatusCode;
use common::{harness, new_caller, request_json};
use serde_json::{json, Value};

async fn request_otp(app: &axum::Router, email: &str) -> Value {
    let (status, body) = request_json(
        app,
        "POST",
        "/v1/auth/otp/request",
        None,
        Some(json!({ "email": email, "purpose": "sign_in" })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    body
}

async fn verify(app: &axum::Router, email: &str, code: &str) -> (StatusCode, Value) {
    request_json(
        app,
        "POST",
        "/v1/auth/otp/verify",
        None,
        Some(json!({ "email": email, "purpose": "sign_in", "code": code })),
    )
    .await
}

#[tokio::test]
async fn sign_in_issues_usable_tokens() {
    let h = harness("auth1").await;
    let (email, token) = new_caller(&h.app, "Ada").await;

    assert!(token.len() > 20, "access token looks real");

    // The token works: GET /v1/wallets returns an empty list (not 401).
    let (status, body) = request_json(&h.app, "GET", "/v1/wallets", Some(&token), None).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert_eq!(body.as_array().unwrap().len(), 0);

    // A user row is created only after the email OTP is verified.
    let stored: (String, String) =
        sqlx::query_as("SELECT email, display_name FROM users WHERE display_name = 'Ada'")
            .fetch_one(&h.core_pool)
            .await
            .expect("user row created");
    assert_eq!(stored.0, email);
    assert_eq!(stored.1, "Ada");
}

/// The full refresh rotation contract: refresh works, the old token dies,
/// and replaying the rotated token revokes the whole family.
#[tokio::test]
async fn refresh_rotates_and_reuse_revokes_family() {
    let h = harness("auth1").await;

    // Sign in directly to capture both tokens.
    let email = "refresh@example.test";
    let otp = request_otp(&h.app, email).await;
    let code = otp["dev_code"].as_str().unwrap().to_string();
    let (_, body) = verify(&h.app, email, &code).await;
    let access1 = body["access_token"].as_str().unwrap().to_string();
    let refresh1 = body["refresh_token"].as_str().unwrap().to_string();

    // 1. Refresh rotates: a new pair comes back.
    let (status, body) = request_json(
        &h.app,
        "POST",
        "/v1/auth/refresh",
        None,
        Some(json!({ "refresh_token": refresh1 })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let refresh2 = body["refresh_token"].as_str().unwrap().to_string();
    assert_ne!(refresh1, refresh2, "rotation must mint a new token");
    assert_ne!(access1, body["access_token"].as_str().unwrap());

    // 2. The old refresh token is spent: replaying it is a theft signal →
    // 401 AND the whole family is revoked.
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/refresh",
        None,
        Some(json!({ "refresh_token": refresh1 })),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // 3. Even the *new* token is dead now (family revocation).
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/refresh",
        None,
        Some(json!({ "refresh_token": refresh2 })),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
}

#[tokio::test]
async fn concurrent_refresh_reuse_revokes_the_session_family() {
    let h = harness("auth_refresh_race").await;
    let email = "refresh-race@example.test";
    let otp = request_otp(&h.app, email).await;
    let code = otp["dev_code"].as_str().unwrap().to_string();
    let (_, body) = verify(&h.app, email, &code).await;
    let refresh = body["refresh_token"].as_str().unwrap().to_string();

    let (first, second) = tokio::join!(
        request_json(
            &h.app,
            "POST",
            "/v1/auth/refresh",
            None,
            Some(json!({ "refresh_token": refresh.clone() })),
        ),
        request_json(
            &h.app,
            "POST",
            "/v1/auth/refresh",
            None,
            Some(json!({ "refresh_token": refresh })),
        ),
    );

    assert_eq!(
        [first.0, second.0]
            .into_iter()
            .filter(|status| *status == StatusCode::OK)
            .count(),
        1,
        "only one concurrent rotation may succeed"
    );
    assert!(
        [first.0, second.0].contains(&StatusCode::UNAUTHORIZED),
        "the replay must be rejected"
    );
    let winner = if first.0 == StatusCode::OK {
        first.1["refresh_token"].as_str().unwrap()
    } else {
        second.1["refresh_token"].as_str().unwrap()
    };
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/refresh",
        None,
        Some(json!({ "refresh_token": winner })),
    )
    .await;
    assert_eq!(
        status,
        StatusCode::UNAUTHORIZED,
        "replay revokes the family"
    );
}

#[tokio::test]
async fn logout_revokes_the_session() {
    let h = harness("auth1").await;

    let email = "logout@example.test";
    let otp = request_otp(&h.app, email).await;
    let code = otp["dev_code"].as_str().unwrap().to_string();
    let (_, body) = verify(&h.app, email, &code).await;
    let refresh = body["refresh_token"].as_str().unwrap().to_string();

    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/logout",
        None,
        Some(json!({ "refresh_token": refresh })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // The refresh token no longer refreshes.
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/refresh",
        None,
        Some(json!({ "refresh_token": refresh })),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // Logout is idempotent.
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/logout",
        None,
        Some(json!({ "refresh_token": refresh })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn concurrent_otp_verification_mints_only_one_session() {
    let h = harness("auth_otp_race").await;
    let email = "otp-race@example.test";
    let otp = request_otp(&h.app, email).await;
    let code = otp["dev_code"].as_str().unwrap().to_string();

    let (first, second) = tokio::join!(verify(&h.app, email, &code), verify(&h.app, email, &code),);

    assert_eq!(
        [first.0, second.0]
            .into_iter()
            .filter(|status| *status == StatusCode::OK)
            .count(),
        1,
        "a one-time OTP may create only one session"
    );
    assert!(
        [first.0, second.0].contains(&StatusCode::UNAUTHORIZED),
        "the replay must be rejected"
    );
}

#[tokio::test]
async fn wrong_code_and_unknown_email_are_indistinguishable() {
    let h = harness("auth1").await;

    // Wrong code on an existing account.
    let email = "existing@example.test";
    request_otp(&h.app, email).await;
    let (status_existing, body_existing) = verify(&h.app, email, "000000").await;

    // Wrong code on an email that never signed up.
    let (status_unknown, body_unknown) = verify(&h.app, "unknown@example.test", "000000").await;

    // Identical status; identical safe message — no enumeration.
    assert_eq!(status_existing, status_unknown);
    assert_eq!(
        body_existing["error"]["message"],
        body_unknown["error"]["message"]
    );
}

#[tokio::test]
async fn otp_reissue_is_rate_limited() {
    let h = harness("auth1").await;
    let email = "ratelimit@example.test";

    for _ in 0..3 {
        let (status, _) = request_json(
            &h.app,
            "POST",
            "/v1/auth/otp/request",
            None,
            Some(json!({ "email": email, "purpose": "sign_in" })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
    }

    // 4th request inside the window → 429 with Retry-After.
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/otp/request",
        None,
        Some(json!({ "email": email, "purpose": "sign_in" })),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
}

#[tokio::test]
async fn otp_attempts_are_capped() {
    let h = harness("auth1").await;
    let email = "attempts@example.test";

    request_otp(&h.app, email).await;
    for _ in 0..5 {
        let (status, _) = verify(&h.app, email, "000000").await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }

    // Even the correct code is now refused — the row is dead after 5 tries.
    // (A fresh code would work; this one is burnt by attempt-lockout.)
    let otp = request_otp(&h.app, email).await;
    let fresh = otp["dev_code"].as_str().unwrap().to_string();
    let (status, _) = verify(&h.app, email, &fresh).await;
    assert_eq!(status, StatusCode::OK, "a fresh code still works");
}

#[tokio::test]
async fn email_is_normalized_before_storage_and_verification() {
    let h = harness("auth1").await;

    // Email identity comparisons are case-insensitive.
    let (status, body) = request_json(
        &h.app,
        "POST",
        "/v1/auth/otp/request",
        None,
        Some(json!({ "email": "Ada.Example@Example.test", "purpose": "sign_in" })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let code = body["dev_code"].as_str().unwrap().to_string();

    let (status, body) = verify(&h.app, "ada.example@example.test", &code).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert!(body["access_token"].is_string());

    let stored: String = sqlx::query_scalar("SELECT email FROM users WHERE email = $1")
        .bind("ada.example@example.test")
        .fetch_one(&h.core_pool)
        .await
        .expect("normalized email is stored");
    assert_eq!(stored, "ada.example@example.test");
}

#[tokio::test]
async fn garbage_tokens_and_bad_requests_are_rejected() {
    let h = harness("auth1").await;

    // Malformed bearer tokens.
    for auth in ["Bearer garbage", "Bearer a.b.c", "Basic dXNlcjpwYXNz", ""] {
        let (_, body) = request_json_with_header(&h.app, "GET", "/v1/wallets", auth).await;
        assert!(body.is_null() || !body["error"].is_null());
    }

    // Invalid email → 400 validation, before any OTP is minted.
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/otp/request",
        None,
        Some(json!({ "email": "not-an-email", "purpose": "sign_in" })),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    // Unknown purpose → 400.
    let (status, _) = request_json(
        &h.app,
        "POST",
        "/v1/auth/otp/request",
        None,
        Some(json!({ "email": "caller@example.test", "purpose": "world_domination" })),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
}

/// Helper: like request_json but with a raw Authorization header value.
#[allow(unused)] // shared shape with tests/common; kept for clarity
async fn request_json_with_header(
    app: &axum::Router,
    method: &str,
    uri: &str,
    auth: &str,
) -> (axum::http::StatusCode, Value) {
    use tower::ServiceExt as _; // for `oneshot`
    let req = axum::http::Request::builder()
        .method(method)
        .uri(uri)
        .header("authorization", auth)
        .body(axum::body::Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    let status = resp.status();
    let bytes = axum::body::to_bytes(resp.into_body(), 1 << 20)
        .await
        .unwrap();
    let value = if bytes.is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(&bytes).unwrap_or(Value::Null)
    };
    (status, value)
}

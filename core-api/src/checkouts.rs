//! Wallet-funded merchant checkout state and ledger hold lifecycle.
//! Money moves only through the ledger; app rows are metadata and replay records.

use crate::auth::{normalize_email, normalize_phone, Caller};
use crate::error::ApiError;
use crate::ledger::pb;
use crate::merchants::MerchantApiKey;
use crate::pin::PinAuth;
use crate::wallets::primary_wallet;
use crate::{ApiResult, AppState};
use axum::extract::{Path, State};
use axum::http::HeaderMap;
use axum::Json;
use chrono::{Duration, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use uuid::Uuid;

const CHECKOUT_SCOPE: &str = "merchant.checkout";

#[derive(Debug, Deserialize)]
pub struct CheckoutBuyer {
    pub email: Option<String>,
    pub phone: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct CreateCheckoutRequest {
    pub amount_minor: i64,
    pub currency: String,
    pub payment_method: String,
    pub buyer: CheckoutBuyer,
    #[serde(default)]
    pub payment_code: Option<String>,
    #[serde(default)]
    pub return_url: Option<String>,
    #[serde(default)]
    pub metadata: Value,
}

#[derive(Debug, Serialize)]
pub struct CheckoutResponse {
    pub id: Uuid,
    pub status: String,
    pub amount_minor: i64,
    pub currency: String,
    pub hold_id: Option<Uuid>,
    pub journal_id: Option<Uuid>,
    pub checkout_url: String,
}

#[derive(Debug, Deserialize)]
pub struct ConfirmCheckoutRequest {
    pub pin_token: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct RefundCheckoutRequest {
    pub amount_minor: Option<i64>,
}

fn idempotency_key(headers: &HeaderMap) -> Result<String, ApiError> {
    let key = headers
        .get("idempotency-key")
        .and_then(|value| value.to_str().ok())
        .map(str::trim)
        .unwrap_or("");
    if key.is_empty() {
        return Err(ApiError::Validation(
            "Idempotency-Key header is required".to_string(),
        ));
    }
    if key.len() > 255 {
        return Err(ApiError::Validation("Idempotency-Key too long".to_string()));
    }
    Ok(key.to_string())
}

fn validate_amount(amount_minor: i64) -> Result<(), ApiError> {
    if amount_minor <= 0 {
        return Err(ApiError::Validation(
            "amount_minor must be greater than zero".to_string(),
        ));
    }
    if amount_minor > 100_000_000_000 {
        return Err(ApiError::Validation(
            "amount_minor exceeds the maximum".to_string(),
        ));
    }
    Ok(())
}

fn validate_currency(currency: &str) -> Result<String, ApiError> {
    match currency.to_ascii_uppercase().as_str() {
        "SLE" => Ok("SLE".to_string()),
        "USD" => Ok("USD".to_string()),
        other => Err(ApiError::Validation(format!(
            "unsupported currency {other}"
        ))),
    }
}

fn request_hash(req: &CreateCheckoutRequest, currency: &str) -> String {
    let buyer_email = req.buyer.email.as_deref().map(str::trim).unwrap_or("");
    let buyer_phone = req.buyer.phone.as_deref().map(str::trim).unwrap_or("");
    let canonical = json!({
        "amount_minor": req.amount_minor,
        "currency": currency,
        "payment_method": req.payment_method,
        "buyer_email": buyer_email,
        "buyer_phone": buyer_phone,
        "payment_code": req.payment_code,
        "return_url": req.return_url,
        "metadata": req.metadata
    })
    .to_string();
    hex::encode(Sha256::digest(canonical.as_bytes()))
}

async fn resolve_buyer(
    state: &AppState,
    buyer: &CheckoutBuyer,
    currency: &str,
) -> Result<(Uuid, Uuid), ApiError> {
    let email = buyer.email.as_deref().map(normalize_email).transpose()?;
    let phone = buyer.phone.as_deref().map(normalize_phone).transpose()?;

    let user_id: Option<Uuid> = if let Some(email) = email {
        sqlx::query_scalar("SELECT id FROM users WHERE lower(email) = $1")
            .bind(email)
            .fetch_optional(&state.pool)
            .await?
    } else if let Some(phone) = phone {
        sqlx::query_scalar("SELECT id FROM users WHERE phone = $1")
            .bind(phone)
            .fetch_optional(&state.pool)
            .await?
    } else {
        None
    };
    let user_id =
        user_id.ok_or_else(|| ApiError::NotFound("buyer account not found".to_string()))?;
    let user_id_str = user_id.to_string();
    let wallet = primary_wallet(state, &user_id_str).await?;
    let account = crate::wallets::get_account(&state.ledger, wallet).await?;
    if account.currency != currency {
        return Err(ApiError::Validation(format!(
            "buyer wallet currency {} does not match checkout currency {currency}",
            account.currency
        )));
    }
    Ok((user_id, wallet))
}

async fn enqueue_webhook(
    state: &AppState,
    merchant_id: Uuid,
    checkout_id: Uuid,
    event_type: &str,
    payload: Value,
) -> Result<(), ApiError> {
    sqlx::query(
        "INSERT INTO webhook_deliveries
         (id, merchant_id, checkout_id, event_type, payload)
         VALUES ($1, $2, $3, $4, $5)
         ON CONFLICT (merchant_id, checkout_id, event_type) DO NOTHING",
    )
    .bind(Uuid::new_v4())
    .bind(merchant_id)
    .bind(checkout_id)
    .bind(event_type)
    .bind(payload)
    .execute(&state.pool)
    .await?;
    Ok(())
}

pub async fn create_checkout(
    State(state): State<AppState>,
    merchant_key: MerchantApiKey,
    headers: HeaderMap,
    Json(req): Json<CreateCheckoutRequest>,
) -> ApiResult<Json<CheckoutResponse>> {
    if !merchant_key
        .scopes
        .iter()
        .any(|scope| scope == "checkouts:write")
    {
        return Err(ApiError::Forbidden(
            "API key lacks checkouts:write".to_string(),
        ));
    }
    if merchant_key.environment == "production" {
        return Err(ApiError::Forbidden(
            "production checkout activation is not enabled".to_string(),
        ));
    }

    let key = idempotency_key(&headers)?;
    validate_amount(req.amount_minor)?;
    let currency = validate_currency(&req.currency)?;
    if !["wallet", "mobile_money", "card", "bank"].contains(&req.payment_method.as_str()) {
        return Err(ApiError::Validation(
            "unsupported payment_method".to_string(),
        ));
    }
    if req.payment_method != "wallet" {
        return Err(ApiError::Validation(
            "only wallet checkout is enabled in this release".to_string(),
        ));
    }
    let hash = request_hash(&req, &currency);

    type StoredCheckout = (Uuid, String, i64, String, Option<Uuid>, Option<Uuid>);
    let existing: Option<StoredCheckout> = sqlx::query_as(
        "SELECT id, status, amount_minor, currency, hold_id, journal_id
         FROM checkouts WHERE merchant_id = $1 AND idempotency_key = $2",
    )
    .bind(merchant_key.merchant_id)
    .bind(&key)
    .fetch_optional(&state.pool)
    .await?;
    if let Some((id, status, amount, stored_currency, hold_id, journal_id)) = existing {
        let stored_hash: Option<String> =
            sqlx::query_scalar("SELECT request_hash FROM checkouts WHERE id = $1")
                .bind(id)
                .fetch_optional(&state.pool)
                .await?
                .flatten();
        if stored_hash.as_deref() != Some(hash.as_str())
            || amount != req.amount_minor
            || stored_currency != currency
        {
            return Err(ApiError::Conflict(
                "Idempotency-Key was already used for a different checkout".to_string(),
            ));
        }
        return Ok(Json(CheckoutResponse {
            id,
            status,
            amount_minor: amount,
            currency,
            hold_id,
            journal_id,
            checkout_url: format!("/checkout/{id}"),
        }));
    }

    let (buyer_user_id, buyer_wallet) = resolve_buyer(&state, &req.buyer, &currency).await?;
    let merchant_settlement: Option<Uuid> =
        sqlx::query_scalar("SELECT settlement_wallet_account_id FROM merchants WHERE id = $1")
            .bind(merchant_key.merchant_id)
            .fetch_optional(&state.pool)
            .await?;
    let merchant_settlement = merchant_settlement.ok_or_else(|| {
        ApiError::Unavailable("merchant settlement wallet is not configured".to_string())
    })?;

    let deterministic = Sha256::digest(format!("{}:{key}", merchant_key.merchant_id).as_bytes());
    let mut uuid_bytes = [0u8; 16];
    uuid_bytes.copy_from_slice(&deterministic.as_slice()[..16]);
    let checkout_id = Uuid::from_bytes(uuid_bytes);
    let expires_at = Utc::now() + Duration::minutes(30);
    let hold_key = format!("{checkout_id}:hold");
    let mut client = state.ledger.client();
    let hold_req = state.ledger.prepare(tonic::Request::new(pb::HoldRequest {
        idempotency_scope: CHECKOUT_SCOPE.to_string(),
        idempotency_key: hold_key,
        account_id: buyer_wallet.to_string(),
        amount_minor: req.amount_minor,
        currency: currency.clone(),
        expires_at: Some(prost_types::Timestamp {
            seconds: expires_at.timestamp(),
            nanos: 0,
        }),
        origin: Some(pb::Origin {
            user_id: buyer_user_id.to_string(),
            channel: "merchant_api".to_string(),
            session_id: String::new(),
            payment_code: req.payment_code.clone().unwrap_or_default(),
        }),
    }));
    let hold = client
        .hold_funds(hold_req)
        .await
        .map_err(ApiError::from)?
        .into_inner();
    let hold_id = Uuid::parse_str(&hold.hold_id).map_err(|_| ApiError::Internal)?;

    sqlx::query(
        "INSERT INTO checkouts
         (id, merchant_id, buyer_user_id, buyer_email, buyer_phone, amount_minor,
          currency, payment_method, status, payment_code, hold_id,
          idempotency_key, request_hash, return_url, metadata, expires_at)
         VALUES ($1,$2,$3,$4,$5,$6,$7,$8,'processing',$9,$10,$11,$12,$13,$14,$15)",
    )
    .bind(checkout_id)
    .bind(merchant_key.merchant_id)
    .bind(buyer_user_id)
    .bind(
        req.buyer
            .email
            .as_deref()
            .map(normalize_email)
            .transpose()?,
    )
    .bind(
        req.buyer
            .phone
            .as_deref()
            .map(normalize_phone)
            .transpose()?,
    )
    .bind(req.amount_minor)
    .bind(&currency)
    .bind("wallet")
    .bind(req.payment_code.as_deref())
    .bind(hold_id)
    .bind(&key)
    .bind(&hash)
    .bind(req.return_url.as_deref())
    .bind(req.metadata)
    .bind(expires_at)
    .execute(&state.pool)
    .await?;

    enqueue_webhook(
        &state,
        merchant_key.merchant_id,
        checkout_id,
        "checkout.created",
        json!({"checkout_id": checkout_id, "status": "processing", "amount_minor": req.amount_minor, "currency": currency}),
    )
    .await?;

    let _ = merchant_settlement;
    Ok(Json(CheckoutResponse {
        id: checkout_id,
        status: "processing".to_string(),
        amount_minor: req.amount_minor,
        currency,
        hold_id: Some(hold_id),
        journal_id: None,
        checkout_url: format!("/checkout/{checkout_id}"),
    }))
}

pub async fn confirm_checkout(
    State(state): State<AppState>,
    caller: Caller,
    pin: Option<PinAuth>,
    headers: HeaderMap,
    Path(checkout_id): Path<Uuid>,
    Json(req): Json<ConfirmCheckoutRequest>,
) -> ApiResult<Json<CheckoutResponse>> {
    let key = idempotency_key(&headers)?;
    type CheckoutRow = (
        Uuid,
        Uuid,
        Uuid,
        i64,
        String,
        Option<Uuid>,
        Option<Uuid>,
        String,
    );
    let row: Option<CheckoutRow> = sqlx::query_as(
        "SELECT id, merchant_id, buyer_user_id, amount_minor, currency,
                hold_id, journal_id, status
         FROM checkouts WHERE id = $1",
    )
    .bind(checkout_id)
    .fetch_optional(&state.pool)
    .await?;
    let (id, merchant_id, buyer_user_id, amount_minor, currency, hold_id, journal_id, status) =
        row.ok_or_else(|| ApiError::NotFound("checkout not found".to_string()))?;
    if buyer_user_id != caller.user_id {
        return Err(ApiError::NotFound("checkout not found".to_string()));
    }
    if status == "succeeded" && journal_id.is_some() {
        return Ok(Json(CheckoutResponse {
            id,
            status,
            amount_minor,
            currency,
            hold_id,
            journal_id,
            checkout_url: format!("/checkout/{id}"),
        }));
    }
    if status != "processing" {
        return Err(ApiError::Conflict(
            "checkout cannot be confirmed in this state".to_string(),
        ));
    }
    let pin = pin.ok_or(ApiError::Unauthorized)?;
    if pin.user_id != caller.user_id && req.pin_token.is_some() {
        return Err(ApiError::Forbidden(
            "pin_token does not belong to this session".to_string(),
        ));
    }
    if pin.user_id != caller.user_id {
        return Err(ApiError::Forbidden(
            "pin_token does not belong to this session".to_string(),
        ));
    }
    let hold_id =
        hold_id.ok_or_else(|| ApiError::Unavailable("checkout hold is unavailable".to_string()))?;
    let settlement: Option<Uuid> =
        sqlx::query_scalar("SELECT settlement_wallet_account_id FROM merchants WHERE id = $1")
            .bind(merchant_id)
            .fetch_optional(&state.pool)
            .await?;
    let settlement = settlement.ok_or_else(|| {
        ApiError::Unavailable("merchant settlement wallet is not configured".to_string())
    })?;

    let mut client = state.ledger.client();
    let capture_req = state
        .ledger
        .prepare(tonic::Request::new(pb::CaptureRequest {
            idempotency_scope: CHECKOUT_SCOPE.to_string(),
            idempotency_key: format!("{checkout_id}:{key}:capture"),
            hold_id: hold_id.to_string(),
            target_account_id: settlement.to_string(),
            origin: Some(pb::Origin {
                user_id: caller.user_id.to_string(),
                channel: "checkout".to_string(),
                session_id: String::new(),
                payment_code: String::new(),
            }),
        }));
    let captured = client
        .capture_hold(capture_req)
        .await
        .map_err(ApiError::from)?
        .into_inner();
    let journal_id = Uuid::parse_str(&captured.journal_id).map_err(|_| ApiError::Internal)?;

    sqlx::query(
        "UPDATE checkouts SET status = 'succeeded', journal_id = $2,
         updated_at = now() WHERE id = $1",
    )
    .bind(checkout_id)
    .bind(journal_id)
    .execute(&state.pool)
    .await?;
    enqueue_webhook(
        &state,
        merchant_id,
        checkout_id,
        "checkout.succeeded",
        json!({"checkout_id": checkout_id, "status": "succeeded", "amount_minor": amount_minor, "currency": currency, "journal_id": journal_id}),
    )
    .await?;

    Ok(Json(CheckoutResponse {
        id,
        status: "succeeded".to_string(),
        amount_minor,
        currency,
        hold_id: Some(hold_id),
        journal_id: Some(journal_id),
        checkout_url: format!("/checkout/{id}"),
    }))
}

pub async fn get_checkout(
    State(state): State<AppState>,
    merchant_key: MerchantApiKey,
    Path(checkout_id): Path<Uuid>,
) -> ApiResult<Json<CheckoutResponse>> {
    if !merchant_key
        .scopes
        .iter()
        .any(|scope| scope == "checkouts:read")
    {
        return Err(ApiError::Forbidden(
            "API key lacks checkouts:read".to_string(),
        ));
    }
    type CheckoutRow = (Uuid, Uuid, i64, String, Option<Uuid>, Option<Uuid>, String);
    let row: Option<CheckoutRow> = sqlx::query_as(
        "SELECT id, merchant_id, amount_minor, currency, hold_id, journal_id, status
         FROM checkouts WHERE id = $1 AND merchant_id = $2",
    )
    .bind(checkout_id)
    .bind(merchant_key.merchant_id)
    .fetch_optional(&state.pool)
    .await?;
    let (id, _, amount_minor, currency, hold_id, journal_id, status) =
        row.ok_or_else(|| ApiError::NotFound("checkout not found".to_string()))?;
    Ok(Json(CheckoutResponse {
        id,
        status,
        amount_minor,
        currency,
        hold_id,
        journal_id,
        checkout_url: format!("/checkout/{id}"),
    }))
}

pub async fn cancel_checkout(
    State(state): State<AppState>,
    merchant_key: MerchantApiKey,
    headers: HeaderMap,
    Path(checkout_id): Path<Uuid>,
) -> ApiResult<Json<CheckoutResponse>> {
    if !merchant_key
        .scopes
        .iter()
        .any(|scope| scope == "checkouts:write")
    {
        return Err(ApiError::Forbidden(
            "API key lacks checkouts:write".to_string(),
        ));
    }
    let key = idempotency_key(&headers)?;
    type CheckoutRow = (Uuid, Uuid, i64, String, Option<Uuid>, Option<Uuid>, String);
    let row: Option<CheckoutRow> = sqlx::query_as(
        "SELECT id, merchant_id, amount_minor, currency, hold_id, journal_id, status
         FROM checkouts WHERE id = $1 AND merchant_id = $2",
    )
    .bind(checkout_id)
    .bind(merchant_key.merchant_id)
    .fetch_optional(&state.pool)
    .await?;
    let (id, merchant_id, amount_minor, currency, hold_id, journal_id, status) =
        row.ok_or_else(|| ApiError::NotFound("checkout not found".to_string()))?;
    if status == "cancelled" {
        return Ok(Json(CheckoutResponse {
            id,
            status,
            amount_minor,
            currency,
            hold_id,
            journal_id,
            checkout_url: format!("/checkout/{id}"),
        }));
    }
    if status != "processing" {
        return Err(ApiError::Conflict(
            "checkout hold cannot be cancelled in this state".to_string(),
        ));
    }
    let hold_id =
        hold_id.ok_or_else(|| ApiError::Unavailable("checkout hold is unavailable".to_string()))?;

    let mut client = state.ledger.client();
    let release_req = state
        .ledger
        .prepare(tonic::Request::new(pb::ReleaseRequest {
            idempotency_scope: CHECKOUT_SCOPE.to_string(),
            idempotency_key: format!("{checkout_id}:{key}:release"),
            hold_id: hold_id.to_string(),
            origin: Some(pb::Origin {
                user_id: String::new(),
                channel: "merchant_api".to_string(),
                session_id: String::new(),
                payment_code: String::new(),
            }),
        }));
    client
        .release_hold(release_req)
        .await
        .map_err(ApiError::from)?;

    sqlx::query("UPDATE checkouts SET status = 'cancelled', updated_at = now() WHERE id = $1")
        .bind(checkout_id)
        .execute(&state.pool)
        .await?;
    enqueue_webhook(
        &state,
        merchant_id,
        checkout_id,
        "checkout.cancelled",
        json!({"checkout_id": checkout_id, "status": "cancelled"}),
    )
    .await?;

    Ok(Json(CheckoutResponse {
        id,
        status: "cancelled".to_string(),
        amount_minor,
        currency,
        hold_id: Some(hold_id),
        journal_id,
        checkout_url: format!("/checkout/{id}"),
    }))
}

pub async fn refund_checkout(
    State(state): State<AppState>,
    merchant_key: MerchantApiKey,
    headers: HeaderMap,
    Path(checkout_id): Path<Uuid>,
    Json(req): Json<RefundCheckoutRequest>,
) -> ApiResult<Json<CheckoutResponse>> {
    if !merchant_key
        .scopes
        .iter()
        .any(|scope| scope == "refunds:write")
    {
        return Err(ApiError::Forbidden(
            "API key lacks refunds:write".to_string(),
        ));
    }
    let key = idempotency_key(&headers)?;
    type CheckoutRow = (
        Uuid,
        Uuid,
        Uuid,
        i64,
        String,
        Option<Uuid>,
        Option<Uuid>,
        String,
    );
    let row: Option<CheckoutRow> = sqlx::query_as(
        "SELECT id, merchant_id, buyer_user_id, amount_minor, currency,
                hold_id, journal_id, status
         FROM checkouts WHERE id = $1 AND merchant_id = $2",
    )
    .bind(checkout_id)
    .bind(merchant_key.merchant_id)
    .fetch_optional(&state.pool)
    .await?;
    let (id, merchant_id, buyer_user_id, amount_minor, currency, hold_id, journal_id, status) =
        row.ok_or_else(|| ApiError::NotFound("checkout not found".to_string()))?;
    let refund_amount = req.amount_minor.unwrap_or(amount_minor);
    validate_amount(refund_amount)?;
    if refund_amount > amount_minor {
        return Err(ApiError::Validation(
            "refund amount cannot exceed checkout amount".to_string(),
        ));
    }
    let request_hash = hex::encode(Sha256::digest(refund_amount.to_be_bytes()));

    let existing: Option<(String, i64, Uuid)> = sqlx::query_as(
        "SELECT request_hash, amount_minor, journal_id FROM checkout_refunds
         WHERE checkout_id = $1 AND idempotency_key = $2",
    )
    .bind(checkout_id)
    .bind(&key)
    .fetch_optional(&state.pool)
    .await?;
    if let Some((stored_hash, stored_amount, refund_journal_id)) = existing {
        if stored_hash != request_hash || stored_amount != refund_amount {
            return Err(ApiError::Conflict(
                "Idempotency-Key was already used for a different refund".to_string(),
            ));
        }
        return Ok(Json(CheckoutResponse {
            id,
            status,
            amount_minor,
            currency,
            hold_id,
            journal_id: Some(refund_journal_id),
            checkout_url: format!("/checkout/{id}"),
        }));
    }
    if status != "succeeded" || journal_id.is_none() {
        return Err(ApiError::Conflict(
            "checkout cannot be refunded in this state".to_string(),
        ));
    }
    let buyer_user_id_str = buyer_user_id.to_string();
    let buyer_wallet = primary_wallet(&state, &buyer_user_id_str).await?;
    let settlement: Option<Uuid> =
        sqlx::query_scalar("SELECT settlement_wallet_account_id FROM merchants WHERE id = $1")
            .bind(merchant_id)
            .fetch_optional(&state.pool)
            .await?;
    let settlement = settlement.ok_or_else(|| {
        ApiError::Unavailable("merchant settlement wallet is not configured".to_string())
    })?;

    let mut client = state.ledger.client();
    let refund_req = state.ledger.prepare(tonic::Request::new(pb::RefundRequest {
        idempotency_scope: CHECKOUT_SCOPE.to_string(),
        idempotency_key: format!("{checkout_id}:{key}:refund"),
        original_journal_id: journal_id.unwrap_or_default().to_string(),
        refund_from_account_id: settlement.to_string(),
        refund_to_account_id: buyer_wallet.to_string(),
        amount_minor: refund_amount,
        origin: Some(pb::Origin {
            user_id: String::new(),
            channel: "merchant_api".to_string(),
            session_id: String::new(),
            payment_code: String::new(),
        }),
    }));
    let refunded = client
        .refund_payment(refund_req)
        .await
        .map_err(ApiError::from)?
        .into_inner();
    let refund_journal_id =
        Uuid::parse_str(&refunded.journal_id).map_err(|_| ApiError::Internal)?;

    sqlx::query(
        "INSERT INTO checkout_refunds
         (id, checkout_id, idempotency_key, request_hash, amount_minor, journal_id)
         VALUES ($1, $2, $3, $4, $5, $6)",
    )
    .bind(Uuid::new_v4())
    .bind(checkout_id)
    .bind(&key)
    .bind(&request_hash)
    .bind(refund_amount)
    .bind(refund_journal_id)
    .execute(&state.pool)
    .await?;

    let refunded_total: i64 = sqlx::query_scalar(
        "SELECT COALESCE(SUM(amount_minor), 0)::bigint FROM checkout_refunds
         WHERE checkout_id = $1",
    )
    .bind(checkout_id)
    .fetch_one(&state.pool)
    .await?;
    let next_status = if refunded_total == amount_minor {
        "refunded"
    } else {
        "succeeded"
    };
    sqlx::query("UPDATE checkouts SET status = $2, updated_at = now() WHERE id = $1")
        .bind(checkout_id)
        .bind(next_status)
        .execute(&state.pool)
        .await?;
    enqueue_webhook(
        &state,
        merchant_id,
        checkout_id,
        "checkout.refunded",
        json!({"checkout_id": checkout_id, "status": next_status, "amount_minor": refund_amount, "refund_journal_id": refund_journal_id}),
    )
    .await?;

    Ok(Json(CheckoutResponse {
        id,
        status: next_status.to_string(),
        amount_minor,
        currency,
        hold_id,
        journal_id: Some(refund_journal_id),
        checkout_url: format!("/checkout/{id}"),
    }))
}

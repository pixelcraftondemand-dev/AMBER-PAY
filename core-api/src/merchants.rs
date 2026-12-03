//! Merchant identity and scoped API-key primitives.
//! This module deliberately does not move money. Money starts moving only
//! when checkout handlers combine these identities with ledger holds.

use crate::auth::Caller;
use crate::error::ApiError;
use crate::ledger::pb;
use crate::{ApiResult, AppState};
use axum::extract::{FromRequestParts, Path, State};
use axum::http::request::Parts;
use axum::Json;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

#[derive(Debug, Serialize)]
pub struct Merchant {
    pub id: Uuid,
    pub name: String,
    pub status: String,
    pub webhook_url: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct CreateMerchantRequest {
    pub name: String,
}

#[derive(Debug, Deserialize)]
pub struct CreateApiKeyRequest {
    pub environment: String,
    pub scopes: Vec<String>,
}

#[derive(Debug, Serialize)]
pub struct ApiKeyCreated {
    pub id: Uuid,
    pub key: String,
    pub key_prefix: String,
    pub environment: String,
    pub scopes: Vec<String>,
}

fn hash_secret(secret: &str) -> String {
    hex::encode(Sha256::digest(secret.as_bytes()))
}

fn validate_environment(environment: &str) -> Result<&'static str, ApiError> {
    match environment.trim() {
        "sandbox" => Ok("sandbox"),
        "production" => Ok("production"),
        _ => Err(ApiError::Validation(
            "environment must be sandbox or production".to_string(),
        )),
    }
}

fn validate_scopes(scopes: &[String]) -> Result<Vec<String>, ApiError> {
    let allowed = ["checkouts:write", "checkouts:read", "refunds:write"];
    let mut out = Vec::new();
    for scope in scopes {
        let scope = scope.trim();
        if !allowed.contains(&scope) {
            return Err(ApiError::Validation(
                "unsupported API-key scope".to_string(),
            ));
        }
        if !out.iter().any(|known| known == scope) {
            out.push(scope.to_string());
        }
    }
    if out.is_empty() {
        return Err(ApiError::Validation(
            "at least one API-key scope is required".to_string(),
        ));
    }
    Ok(out)
}

pub async fn create_merchant(
    State(state): State<AppState>,
    caller: Caller,
    Json(req): Json<CreateMerchantRequest>,
) -> ApiResult<Json<Merchant>> {
    let name = req.name.trim();
    if name.is_empty() || name.len() > 120 {
        return Err(ApiError::Validation(
            "merchant name must be 1–120 characters".to_string(),
        ));
    }

    let existing: Option<(Uuid,)> =
        sqlx::query_as("SELECT id FROM merchants WHERE owner_user_id = $1")
            .bind(caller.user_id)
            .fetch_optional(&state.pool)
            .await?;

    let merchant_id = existing.map(|row| row.0).unwrap_or_else(Uuid::new_v4);

    if existing.is_none() {
        let mut client = state.ledger.client();
        let req = state
            .ledger
            .prepare(tonic::Request::new(pb::CreateAccountRequest {
                owner_type: "merchant".to_string(),
                owner_id: merchant_id.to_string(),
                account_type: "wallet".to_string(),
                currency: "SLE".to_string(),
                name: format!("{name} settlement"),
            }));
        let account = client
            .create_account(req)
            .await
            .map_err(ApiError::from)?
            .into_inner();
        let settlement_account =
            Uuid::parse_str(&account.account_id).map_err(|_| ApiError::Internal)?;

        sqlx::query(
            "INSERT INTO merchants
             (id, owner_user_id, name, status, settlement_wallet_account_id)
             VALUES ($1, $2, $3, 'active', $4)",
        )
        .bind(merchant_id)
        .bind(caller.user_id)
        .bind(name)
        .bind(settlement_account)
        .execute(&state.pool)
        .await?;
    } else {
        sqlx::query("UPDATE merchants SET name = $2, updated_at = now() WHERE id = $1")
            .bind(merchant_id)
            .bind(name)
            .execute(&state.pool)
            .await?;
    }

    let row: Option<(Uuid, String, String, Option<String>)> = sqlx::query_as(
        "SELECT id, name, status, webhook_url FROM merchants
         WHERE owner_user_id = $1",
    )
    .bind(caller.user_id)
    .fetch_optional(&state.pool)
    .await?;

    let (id, name, status, webhook_url) =
        row.ok_or_else(|| ApiError::Unavailable("merchant could not be created".to_string()))?;
    Ok(Json(Merchant {
        id,
        name,
        status,
        webhook_url,
    }))
}

pub async fn get_my_merchant(
    State(state): State<AppState>,
    caller: Caller,
) -> ApiResult<Json<Merchant>> {
    let row: Option<(Uuid, String, String, Option<String>)> = sqlx::query_as(
        "SELECT id, name, status, webhook_url FROM merchants
         WHERE owner_user_id = $1",
    )
    .bind(caller.user_id)
    .fetch_optional(&state.pool)
    .await?;

    let (id, name, status, webhook_url) =
        row.ok_or_else(|| ApiError::NotFound("merchant not found".to_string()))?;
    Ok(Json(Merchant {
        id,
        name,
        status,
        webhook_url,
    }))
}

pub async fn create_api_key(
    State(state): State<AppState>,
    caller: Caller,
    Path(merchant_id): Path<Uuid>,
    Json(req): Json<CreateApiKeyRequest>,
) -> ApiResult<Json<ApiKeyCreated>> {
    let environment = validate_environment(&req.environment)?.to_string();
    let scopes = validate_scopes(&req.scopes)?;

    let owned: Option<(Uuid,)> =
        sqlx::query_as("SELECT id FROM merchants WHERE id = $1 AND owner_user_id = $2")
            .bind(merchant_id)
            .bind(caller.user_id)
            .fetch_optional(&state.pool)
            .await?;
    owned.ok_or_else(|| ApiError::NotFound("merchant not found".to_string()))?;

    let mut random = [0u8; 32];
    rand::rngs::OsRng.fill_bytes(&mut random);
    let secret = hex::encode(random);
    let key = format!("amber_{environment}_{secret}");
    let key_prefix = key.chars().take(18).collect::<String>();
    let id = Uuid::new_v4();

    sqlx::query(
        "INSERT INTO merchant_api_keys
         (id, merchant_id, key_prefix, key_hash, scopes, environment)
         VALUES ($1, $2, $3, $4, $5, $6)",
    )
    .bind(id)
    .bind(merchant_id)
    .bind(&key_prefix)
    .bind(hash_secret(&key))
    .bind(&scopes)
    .bind(&environment)
    .execute(&state.pool)
    .await?;

    Ok(Json(ApiKeyCreated {
        id,
        key,
        key_prefix,
        environment,
        scopes,
    }))
}

#[derive(Debug, Clone)]
pub struct MerchantApiKey {
    pub merchant_id: Uuid,
    pub scopes: Vec<String>,
    pub environment: String,
}

#[axum::async_trait]
impl FromRequestParts<AppState> for MerchantApiKey {
    type Rejection = ApiError;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        let key = parts
            .headers
            .get("x-api-key")
            .and_then(|value| value.to_str().ok())
            .map(str::trim)
            .filter(|value| value.starts_with("amber_"))
            .ok_or(ApiError::Unauthorized)?;

        let row: Option<(Uuid, Vec<String>, String)> = sqlx::query_as(
            "SELECT merchant_id, scopes, environment
             FROM merchant_api_keys
             WHERE key_hash = $1 AND revoked_at IS NULL",
        )
        .bind(hash_secret(key))
        .fetch_optional(&state.pool)
        .await?;

        let (merchant_id, scopes, environment) = row.ok_or(ApiError::Unauthorized)?;
        Ok(MerchantApiKey {
            merchant_id,
            scopes,
            environment,
        })
    }
}

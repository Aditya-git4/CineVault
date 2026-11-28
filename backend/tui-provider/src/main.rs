mod config;
mod models;
mod net;
mod providers;
mod service;

use std::net::SocketAddr;
use std::sync::Arc;

use axum::extract::{Query, Request, State};
use axum::http::{HeaderMap, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use serde::Deserialize;
use serde_json::json;
use subtle::ConstantTimeEq;
use tower_http::limit::RequestBodyLimitLayer;
use tracing::{info, warn};

use crate::config::AppConfig;
use crate::models::{PlaybackStatus, ProviderError};
use crate::service::TuiProviderService;

#[derive(Clone)]
struct AppState {
    service: Arc<TuiProviderService>,
    internal_token: Option<String>,
}

#[derive(Deserialize)]
struct SearchParams {
    q: Option<String>,
    page: Option<usize>,
    provider: Option<String>,
}

#[derive(Deserialize)]
struct DetailsParams {
    id: Option<String>,
    provider: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlaybackParams {
    media_id: Option<String>,
    id: Option<String>,
    title: Option<String>,
    year: Option<String>,
    release_year: Option<String>,
    media_type: Option<String>,
    season: Option<u32>,
    episode: Option<u32>,
    imdb_id: Option<String>,
    provider: Option<String>,
    exclude_moviebox: Option<bool>,
}

/// Constant-time authentication middleware for internal Node.js <-> Rust communication.
/// Enforces `X-Internal-Token` or `Authorization: Bearer <token>` on ALL `/api/tui/*` endpoints.
/// Fails closed with 503 if `TUI_PROVIDER_INTERNAL_TOKEN` is unset.
async fn verify_internal_auth(
    State(state): State<AppState>,
    req: Request,
    next: Next,
) -> Response {
    let Some(expected) = state.internal_token.as_deref() else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "error": "TUI_PROVIDER_INTERNAL_TOKEN is not configured; internal provider API is locked."
            })),
        )
            .into_response();
    };

    let provided = extract_token(req.headers());
    let authorized = provided
        .as_deref()
        .map(|p| {
            let a = p.as_bytes();
            let b = expected.as_bytes();
            a.len() == b.len() && bool::from(a.ct_eq(b))
        })
        .unwrap_or(false);

    if !authorized {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({
                "error": "Unauthorized internal service request."
            })),
        )
            .into_response();
    }

    next.run(req).await
}

fn extract_token(headers: &HeaderMap) -> Option<String> {
    if let Some(val) = headers.get("x-internal-token").and_then(|v| v.to_str().ok()) {
        let trimmed = val.trim();
        if !trimmed.is_empty() {
            return Some(trimmed.to_string());
        }
    }
    if let Some(auth) = headers.get("authorization").and_then(|v| v.to_str().ok()) {
        let trimmed = auth.trim();
        if let Some(rest) = trimmed
            .strip_prefix("Bearer ")
            .or_else(|| trimmed.strip_prefix("bearer "))
        {
            let token = rest.trim();
            if !token.is_empty() {
                return Some(token.to_string());
            }
        }
    }
    None
}

async fn liveness_healthz() -> impl IntoResponse {
    (
        StatusCode::OK,
        Json(json!({ "status": "ok", "service": "cinevault-tui-provider" })),
    )
}

async fn api_health(State(state): State<AppState>) -> impl IntoResponse {
    let report = state.service.check_health().await;
    (StatusCode::OK, Json(report))
}

async fn api_providers(State(state): State<AppState>) -> impl IntoResponse {
    let providers = state.service.list_providers();
    (StatusCode::OK, Json(json!({ "providers": providers })))
}

async fn api_search(
    State(state): State<AppState>,
    Query(params): Query<SearchParams>,
) -> impl IntoResponse {
    let query = params.q.unwrap_or_default().trim().to_string();
    if query.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "Query parameter 'q' is required." })),
        )
            .into_response();
    }
    let page = params.page.unwrap_or(1).clamp(1, 20);
    let items = state
        .service
        .search(&query, page, params.provider.as_deref())
        .await;
    (
        StatusCode::OK,
        Json(json!({
            "query": query,
            "page": page,
            "count": items.len(),
            "items": items
        })),
    )
        .into_response()
}

async fn api_details(
    State(state): State<AppState>,
    Query(params): Query<DetailsParams>,
) -> impl IntoResponse {
    let id = params.id.unwrap_or_default().trim().to_string();
    if id.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "Query parameter 'id' is required." })),
        )
            .into_response();
    }
    match state.service.details(&id, params.provider.as_deref()).await {
        Ok(details) => (StatusCode::OK, Json(details)).into_response(),
        Err(ProviderError::NotConfigured) => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({ "error": "No headless sub-provider is configured." })),
        )
            .into_response(),
        Err(ProviderError::AuthRequired) => (
            StatusCode::FORBIDDEN,
            Json(json!({ "error": "Upstream provider requires authentication." })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::BAD_GATEWAY,
            Json(json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

async fn api_availability(
    State(state): State<AppState>,
    Query(params): Query<PlaybackParams>,
) -> impl IntoResponse {
    let media_id = params
        .media_id
        .clone()
        .or_else(|| params.id.clone())
        .unwrap_or_default();
    let title = params.title.unwrap_or_default();
    let year = params.year.or(params.release_year);
    let media_type = params.media_type.unwrap_or_else(|| "MOVIE".to_string());
    let season = params.season.unwrap_or(if media_type.eq_ignore_ascii_case("MOVIE") { 0 } else { 1 });
    let episode = params.episode.unwrap_or(if media_type.eq_ignore_ascii_case("MOVIE") { 0 } else { 1 });

    let result = state
        .service
        .resolve_media(
            &media_id,
            params.id.as_deref(),
            &title,
            year.as_deref(),
            &media_type,
            season,
            episode,
            params.imdb_id.as_deref(),
            params.provider.as_deref(),
            params.exclude_moviebox.unwrap_or(false),
        )
        .await;

    (StatusCode::OK, Json(result))
}

async fn api_sources(
    State(state): State<AppState>,
    Query(params): Query<PlaybackParams>,
) -> impl IntoResponse {
    let media_id = params
        .media_id
        .clone()
        .or_else(|| params.id.clone())
        .unwrap_or_default();
    let title = params.title.unwrap_or_default();
    let year = params.year.or(params.release_year);
    let media_type = params.media_type.unwrap_or_else(|| "MOVIE".to_string());
    let season = params.season.unwrap_or(0);
    let episode = params.episode.unwrap_or(0);

    let result = state
        .service
        .resolve_media(
            &media_id,
            params.id.as_deref(),
            &title,
            year.as_deref(),
            &media_type,
            season,
            episode,
            params.imdb_id.as_deref(),
            params.provider.as_deref(),
            params.exclude_moviebox.unwrap_or(false),
        )
        .await;

    let status = match result.status {
        PlaybackStatus::Available => StatusCode::OK,
        PlaybackStatus::DrmProtected | PlaybackStatus::AuthenticationRequired => {
            StatusCode::FORBIDDEN
        }
        PlaybackStatus::ProviderUnavailable => StatusCode::SERVICE_UNAVAILABLE,
        _ => StatusCode::NOT_FOUND,
    };

    (status, Json(result))
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sig.recv().await;
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
    info!("Shutdown signal received; draining cinevault-tui-provider");
}

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "info".into()),
        )
        .init();

    let config = AppConfig::from_env();
    if config.internal_token.is_none() {
        warn!("TUI_PROVIDER_INTERNAL_TOKEN is not set; keep this service strictly on an internal Docker network.");
    }

    let service = TuiProviderService::from_config(&config)
        .expect("Failed to initialize TuiProviderService HTTP client");

    let state = AppState {
        service: Arc::new(service),
        internal_token: config.internal_token.clone(),
    };

    let protected_api = Router::new()
        .route("/api/tui/health", get(api_health))
        .route("/api/tui/providers", get(api_providers))
        .route("/api/tui/search", get(api_search))
        .route("/api/tui/details", get(api_details))
        .route("/api/tui/availability", get(api_availability))
        .route("/api/tui/sources", get(api_sources))
        .route_layer(middleware::from_fn_with_state(
            state.clone(),
            verify_internal_auth,
        ));

    let app = Router::new()
        .route("/healthz", get(liveness_healthz))
        .merge(protected_api)
        .layer(RequestBodyLimitLayer::new(64 * 1024))
        .with_state(state);

    let addr: SocketAddr = format!("{}:{}", config.host, config.port)
        .parse()
        .expect("Invalid TUI_HOST / TUI_PORT bind address");

    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .expect("Failed to bind TCP listener");

    info!(
        "CineVault optional headless Rust provider listening on http://{}",
        addr
    );

    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await
        .expect("HTTP server failed");
}

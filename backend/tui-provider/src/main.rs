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
use tracing::{error, info};

use crate::config::{AppConfig, MIN_INTERNAL_TOKEN_LEN};
use crate::models::{PlaybackStatus, ProviderError};
use crate::service::TuiProviderService;

#[derive(Clone)]
struct AppState {
    service: Arc<TuiProviderService>,
    internal_token: String,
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
/// Fails closed if the configured token is somehow empty/too short.
async fn verify_internal_auth(
    State(state): State<AppState>,
    req: Request,
    next: Next,
) -> Response {
    let expected = state.internal_token.trim();
    if expected.len() < MIN_INTERNAL_TOKEN_LEN {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "error": "TUI_PROVIDER_INTERNAL_TOKEN is not validly configured; internal provider API is locked."
            })),
        )
            .into_response();
    }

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

fn build_router(state: AppState) -> Router {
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

    Router::new()
        .route("/healthz", get(liveness_healthz))
        .merge(protected_api)
        .layer(RequestBodyLimitLayer::new(64 * 1024))
        .with_state(state)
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
    let internal_token = match config.validate_internal_token() {
        Ok(token) => token,
        Err(reason) => {
            error!("{}", reason);
            std::process::exit(1);
        }
    };

    let service = TuiProviderService::from_config(&config)
        .expect("Failed to initialize TuiProviderService HTTP client");

    let state = AppState {
        service: Arc::new(service),
        internal_token,
    };

    let app = build_router(state);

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

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    fn test_config(token: Option<&str>) -> AppConfig {
        AppConfig {
            host: "127.0.0.1".to_string(),
            port: 0,
            internal_token: token.map(str::to_string),
            request_timeout: Duration::from_secs(2),
            max_concurrency: 4,
            moviebox_upstream_url: None,
            moviebox_auth_token: None,
            fourkhdhub_upstream_url: None,
            dramachi_upstream_url: None,
            stremio_addon_urls: vec![],
        }
    }

    #[test]
    fn startup_refuses_missing_or_short_token() {
        assert!(test_config(None).validate_internal_token().is_err());
        assert!(test_config(Some("too-short")).validate_internal_token().is_err());
        assert!(test_config(Some("0123456789abcdef0123456789abcdef"))
            .validate_internal_token()
            .is_ok());
    }

    #[tokio::test]
    async fn api_tui_requires_internal_token_while_healthz_stays_accessible() {
        let secret = "0123456789abcdef0123456789abcdef";
        let cfg = test_config(Some(secret));
        let service = TuiProviderService::from_config(&cfg).unwrap();
        let app = build_router(AppState {
            service: Arc::new(service),
            internal_token: secret.to_string(),
        });

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        let client = reqwest::Client::new();
        let base = format!("http://{}", addr);

        // 1. /healthz stays accessible for internal Docker healthchecks without auth
        let hz = client.get(format!("{}/healthz", base)).send().await.unwrap();
        assert_eq!(hz.status(), StatusCode::OK);

        // 2. /api/tui/* without token or with wrong token returns 401
        let unauth = client
            .get(format!("{}/api/tui/providers", base))
            .send()
            .await
            .unwrap();
        assert_eq!(unauth.status(), StatusCode::UNAUTHORIZED);

        let wrong = client
            .get(format!("{}/api/tui/health", base))
            .header("X-Internal-Token", "wrong-token-value-123456")
            .send()
            .await
            .unwrap();
        assert_eq!(wrong.status(), StatusCode::UNAUTHORIZED);

        // 3. /api/tui/* with valid X-Internal-Token returns 200
        let ok = client
            .get(format!("{}/api/tui/providers", base))
            .header("X-Internal-Token", secret)
            .send()
            .await
            .unwrap();
        assert_eq!(ok.status(), StatusCode::OK);

        handle.abort();
    }

    #[tokio::test]
    async fn middleware_fails_closed_with_503_if_internal_token_is_empty() {
        let cfg = test_config(None);
        let service = TuiProviderService::from_config(&cfg).unwrap();
        let app = build_router(AppState {
            service: Arc::new(service),
            internal_token: String::new(),
        });

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        let client = reqwest::Client::new();
        let resp = client
            .get(format!("http://{}/api/tui/health", addr))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::SERVICE_UNAVAILABLE);

        handle.abort();
    }
}

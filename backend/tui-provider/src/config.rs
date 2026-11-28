use std::env;
use std::time::Duration;

/// Server-side runtime configuration for the optional headless Rust provider service.
/// All upstream URLs and internal auth secrets come strictly from environment variables.
#[derive(Debug, Clone)]
pub struct AppConfig {
    pub host: String,
    pub port: u16,
    pub internal_token: Option<String>,
    pub request_timeout: Duration,
    pub max_concurrency: usize,
    pub moviebox_upstream_url: Option<String>,
    pub moviebox_auth_token: Option<String>,
    pub fourkhdhub_upstream_url: Option<String>,
    pub dramachi_upstream_url: Option<String>,
    pub stremio_addon_urls: Vec<String>,
}

impl AppConfig {
    pub fn from_env() -> Self {
        let host = read_non_empty("TUI_HOST").unwrap_or_else(|| "0.0.0.0".to_string());
        let port = env::var("TUI_PORT")
            .ok()
            .and_then(|v| v.parse::<u16>().ok())
            .unwrap_or(8090);

        let timeout_ms = env::var("TUI_REQUEST_TIMEOUT_MS")
            .ok()
            .and_then(|v| v.parse::<u64>().ok())
            .unwrap_or(8_000)
            .clamp(1_000, 30_000);

        let max_concurrency = env::var("TUI_MAX_CONCURRENCY")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .unwrap_or(16)
            .clamp(1, 64);

        let stremio_addon_urls = read_non_empty("TUI_STREMIO_ADDON_URLS")
            .map(|raw| {
                raw.split(',')
                    .map(|s| s.trim().trim_end_matches('/').to_string())
                    .filter(|s| s.starts_with("http://") || s.starts_with("https://"))
                    .collect()
            })
            .unwrap_or_default();

        Self {
            host,
            port,
            internal_token: read_non_empty("TUI_PROVIDER_INTERNAL_TOKEN")
                .or_else(|| read_non_empty("TUI_INTERNAL_TOKEN")),
            request_timeout: Duration::from_millis(timeout_ms),
            max_concurrency,
            moviebox_upstream_url: read_url("TUI_MOVIEBOX_UPSTREAM_URL"),
            moviebox_auth_token: read_non_empty("TUI_MOVIEBOX_AUTH_TOKEN"),
            fourkhdhub_upstream_url: read_url("TUI_FOURKHDHUB_UPSTREAM_URL"),
            dramachi_upstream_url: read_url("TUI_DRAMACHI_UPSTREAM_URL"),
            stremio_addon_urls,
        }
    }
}

fn read_non_empty(key: &str) -> Option<String> {
    env::var(key)
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
}

fn read_url(key: &str) -> Option<String> {
    read_non_empty(key)
        .map(|v| v.trim_end_matches('/').to_string())
        .filter(|v| v.starts_with("http://") || v.starts_with("https://"))
}

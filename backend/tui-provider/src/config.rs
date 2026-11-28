use std::env;
use std::time::Duration;

/// Minimum length enforced for `TUI_PROVIDER_INTERNAL_TOKEN` so weak or empty
/// secrets can never unlock the internal Rust provider API.
pub const MIN_INTERNAL_TOKEN_LEN: usize = 16;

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

    /// Validates that `TUI_PROVIDER_INTERNAL_TOKEN` is set and meets minimum length.
    /// The service MUST refuse startup when this returns `Err`.
    pub fn validate_internal_token(&self) -> Result<String, String> {
        validate_internal_token_str(self.internal_token.as_deref())
    }
}

pub fn validate_internal_token_str(raw: Option<&str>) -> Result<String, String> {
    let token = raw.map(str::trim).filter(|s| !s.is_empty()).ok_or_else(|| {
        "TUI_PROVIDER_INTERNAL_TOKEN is required; refusing to start unauthenticated cinevault-tui-provider."
            .to_string()
    })?;
    if token.len() < MIN_INTERNAL_TOKEN_LEN {
        return Err(format!(
            "TUI_PROVIDER_INTERNAL_TOKEN is too short (minimum {} characters required); refusing to start cinevault-tui-provider.",
            MIN_INTERNAL_TOKEN_LEN
        ));
    }
    Ok(token.to_string())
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_missing_or_blank_internal_token() {
        assert!(validate_internal_token_str(None).is_err());
        assert!(validate_internal_token_str(Some("")).is_err());
        assert!(validate_internal_token_str(Some("    ")).is_err());
    }

    #[test]
    fn rejects_short_internal_token() {
        assert!(validate_internal_token_str(Some("short-token")).is_err());
        assert!(validate_internal_token_str(Some("123456789012345")).is_err());
    }

    #[test]
    fn accepts_strong_internal_token() {
        let valid = "0123456789abcdef0123456789abcdef";
        assert_eq!(
            validate_internal_token_str(Some(valid)).unwrap(),
            valid.to_string()
        );
    }
}

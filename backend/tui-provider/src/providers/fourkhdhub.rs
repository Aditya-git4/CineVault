use std::collections::HashMap;
use std::time::Instant;

use async_trait::async_trait;
use chrono::Utc;
use reqwest::Client;
use serde_json::Value;

use crate::models::{
    CatalogItem, MediaDetails, PlaybackStatus, ProviderCapabilities, ProviderError,
    ProviderHealthRecord, ProviderKind, ReleaseResult,
};
use crate::net::{build_normalized_source, looks_drm_protected};
use crate::providers::{Provider, ReleaseProvider};

/// Headless 4KHDHub adapter (high-bitrate movie & series releases) implementing
/// MovieBox-Tui's `Provider` + `ReleaseProvider` traits against a configured upstream endpoint.
pub struct FourKhdHubProvider {
    client: Client,
    base_url: Option<String>,
}

impl FourKhdHubProvider {
    pub fn new(client: Client, base_url: Option<String>) -> Self {
        Self { client, base_url }
    }
}

#[async_trait]
impl Provider for FourKhdHubProvider {
    fn id(&self) -> ProviderKind {
        ProviderKind::FourKhdHub
    }

    fn capabilities(&self) -> ProviderCapabilities {
        ProviderCapabilities {
            search: true,
            details: true,
            releases: true,
            supported_media_types: vec!["MOVIE".to_string(), "SERIES".to_string()],
        }
    }

    fn is_configured(&self) -> bool {
        self.base_url.is_some()
    }

    async fn check_health(&self) -> ProviderHealthRecord {
        let now = Utc::now().to_rfc3339();
        let Some(base) = &self.base_url else {
            return ProviderHealthRecord {
                id: self.id().as_id().to_string(),
                name: self.id().display_name().to_string(),
                configured: false,
                enabled: false,
                healthy: false,
                latency_ms: None,
                supported_media_types: self.capabilities().supported_media_types,
                capabilities: self.capabilities(),
                message: "TUI_FOURKHDHUB_UPSTREAM_URL not set".to_string(),
                checked_at: now,
            };
        };

        let started = Instant::now();
        let probe = format!("{}/health", base);
        let healthy = match self.client.get(&probe).send().await {
            Ok(resp) => resp.status().is_success(),
            Err(_) => false,
        };

        ProviderHealthRecord {
            id: self.id().as_id().to_string(),
            name: self.id().display_name().to_string(),
            configured: true,
            enabled: true,
            healthy,
            latency_ms: Some(started.elapsed().as_millis() as u64),
            supported_media_types: self.capabilities().supported_media_types,
            capabilities: self.capabilities(),
            message: if healthy {
                "4KHDHub upstream reachable".to_string()
            } else {
                "4KHDHub upstream unreachable".to_string()
            },
            checked_at: now,
        }
    }

    async fn search(&self, query: &str, page: usize) -> Result<Vec<CatalogItem>, ProviderError> {
        let base = self.base_url.as_ref().ok_or(ProviderError::NotConfigured)?;
        let resp = self
            .client
            .get(format!("{}/search", base))
            .query(&[("q", query), ("page", &page.to_string())])
            .send()
            .await
            .map_err(|e| ProviderError::Upstream(e.to_string()))?;

        if !resp.status().is_success() {
            return Err(ProviderError::Upstream(format!("HTTP {}", resp.status())));
        }
        let json: Value = resp
            .json()
            .await
            .map_err(|e| ProviderError::Parse(e.to_string()))?;

        let arr = json
            .get("items")
            .or_else(|| json.get("results"))
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();

        Ok(arr
            .into_iter()
            .filter_map(|item| {
                let id = item.get("id").and_then(|v| v.as_str())?.trim().to_string();
                let title = item.get("title").and_then(|v| v.as_str())?.trim().to_string();
                if id.is_empty() || title.is_empty() {
                    return None;
                }
                Some(CatalogItem {
                    id,
                    provider_id: self.id().as_id().to_string(),
                    provider_name: self.id().display_name().to_string(),
                    title,
                    original_title: item.get("originalTitle").and_then(|v| v.as_str()).map(String::from),
                    release_year: item.get("year").and_then(|v| v.as_str()).map(String::from),
                    media_type: item
                        .get("mediaType")
                        .and_then(|v| v.as_str())
                        .unwrap_or("MOVIE")
                        .to_ascii_uppercase(),
                    poster_url: item.get("poster").and_then(|v| v.as_str()).map(String::from),
                    imdb_id: item.get("imdbId").and_then(|v| v.as_str()).map(String::from),
                })
            })
            .collect())
    }

    async fn details(&self, id: &str) -> Result<MediaDetails, ProviderError> {
        let base = self.base_url.as_ref().ok_or(ProviderError::NotConfigured)?;
        let resp = self
            .client
            .get(format!("{}/details/{}", base, id))
            .send()
            .await
            .map_err(|e| ProviderError::Upstream(e.to_string()))?;

        if !resp.status().is_success() {
            return Err(ProviderError::Upstream(format!("HTTP {}", resp.status())));
        }
        let json: Value = resp
            .json()
            .await
            .map_err(|e| ProviderError::Parse(e.to_string()))?;

        Ok(MediaDetails {
            id: id.to_string(),
            provider_id: self.id().as_id().to_string(),
            provider_name: self.id().display_name().to_string(),
            title: json
                .get("title")
                .and_then(|v| v.as_str())
                .unwrap_or("Unknown")
                .to_string(),
            original_title: json.get("originalTitle").and_then(|v| v.as_str()).map(String::from),
            release_year: json.get("year").and_then(|v| v.as_str()).map(String::from),
            media_type: json
                .get("mediaType")
                .and_then(|v| v.as_str())
                .unwrap_or("MOVIE")
                .to_ascii_uppercase(),
            overview: json.get("overview").and_then(|v| v.as_str()).map(String::from),
            has_resource: true,
            imdb_id: json.get("imdbId").and_then(|v| v.as_str()).map(String::from),
            episodes: vec![],
        })
    }
}

#[async_trait]
impl ReleaseProvider for FourKhdHubProvider {
    async fn resolve_releases(
        &self,
        id: &str,
        _media_type: &str,
        season: u32,
        episode: u32,
    ) -> Result<ReleaseResult, ProviderError> {
        let base = self.base_url.as_ref().ok_or(ProviderError::NotConfigured)?;
        let resp = self
            .client
            .get(format!("{}/releases/{}", base, id))
            .query(&[("season", &season.to_string()), ("episode", &episode.to_string())])
            .send()
            .await
            .map_err(|e| ProviderError::Upstream(e.to_string()))?;

        if resp.status().as_u16() == 401 || resp.status().as_u16() == 403 {
            return Err(ProviderError::AuthRequired);
        }
        if !resp.status().is_success() {
            return Err(ProviderError::Upstream(format!("HTTP {}", resp.status())));
        }

        let json: Value = resp
            .json()
            .await
            .map_err(|e| ProviderError::Parse(e.to_string()))?;
        if looks_drm_protected(&json.to_string()) {
            return Ok(ReleaseResult {
                status: PlaybackStatus::DrmProtected,
                sources: vec![],
                subtitles: vec![],
                message: Some("DRM-protected release rejected.".to_string()),
            });
        }

        let arr = json
            .get("sources")
            .or_else(|| json.get("releases"))
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();

        let mut sources = Vec::new();
        for (idx, item) in arr.iter().enumerate() {
            let Some(uri) = item
                .get("uri")
                .or_else(|| item.get("url"))
                .and_then(|v| v.as_str())
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
            else {
                continue;
            };
            let quality = item.get("quality").and_then(|v| v.as_str()).unwrap_or("1080p");
            let format_hint = item.get("format").and_then(|v| v.as_str()).unwrap_or("");
            let lang = item.get("audioLanguage").and_then(|v| v.as_str()).unwrap_or("Original");
            let headers: HashMap<String, String> = item
                .get("headers")
                .and_then(|v| v.as_object())
                .map(|m| {
                    m.iter()
                        .filter_map(|(k, v)| v.as_str().map(|sv| (k.clone(), sv.to_string())))
                        .collect()
                })
                .unwrap_or_default();

            if let Some(norm) = build_normalized_source(
                self.id().display_name(),
                self.id().as_id(),
                uri,
                format_hint,
                quality,
                lang,
                headers,
                vec![],
                false,
                format!("tui_4k_{}_{}", id, idx),
            ) {
                if norm.supported {
                    sources.push(norm);
                }
            }
        }

        Ok(ReleaseResult {
            status: if sources.is_empty() {
                PlaybackStatus::NoStreamFound
            } else {
                PlaybackStatus::Available
            },
            sources,
            subtitles: vec![],
            message: None,
        })
    }
}

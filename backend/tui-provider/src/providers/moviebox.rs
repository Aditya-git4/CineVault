use std::collections::HashMap;
use std::time::Instant;

use async_trait::async_trait;
use chrono::Utc;
use reqwest::Client;
use serde_json::Value;

use crate::models::{
    CatalogItem, EpisodeSummary, MediaDetails, NormalizedSubtitle, PlaybackStatus,
    ProviderCapabilities, ProviderError, ProviderHealthRecord, ProviderKind, ReleaseResult,
};
use crate::net::{build_normalized_source, detect_subtitle_mime, looks_drm_protected};
use crate::providers::{Provider, ReleaseProvider};

/// Headless MovieBox adapter implementing the MovieBox-Tui Provider/ReleaseProvider traits
/// against a configured self-hosted MovieBox HTTP upstream (never hardcoded).
pub struct TuiMovieBoxProvider {
    client: Client,
    base_url: Option<String>,
    auth_token: Option<String>,
}

impl TuiMovieBoxProvider {
    pub fn new(client: Client, base_url: Option<String>, auth_token: Option<String>) -> Self {
        Self {
            client,
            base_url,
            auth_token,
        }
    }

    fn apply_auth(&self, req: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        if let Some(token) = &self.auth_token {
            let value = if token.to_ascii_lowercase().starts_with("bearer ") {
                token.clone()
            } else {
                format!("Bearer {}", token)
            };
            req.header("Authorization", value)
        } else {
            req
        }
    }

    fn extract_items(json: &Value) -> Vec<Value> {
        json.get("items")
            .or_else(|| json.pointer("/data/items"))
            .or_else(|| json.get("results"))
            .or_else(|| json.get("subjects"))
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default()
    }
}

#[async_trait]
impl Provider for TuiMovieBoxProvider {
    fn id(&self) -> ProviderKind {
        ProviderKind::MovieBox
    }

    fn capabilities(&self) -> ProviderCapabilities {
        ProviderCapabilities {
            search: true,
            details: true,
            releases: true,
            supported_media_types: vec![
                "MOVIE".to_string(),
                "SERIES".to_string(),
                "ANIME".to_string(),
            ],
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
                message: "TUI_MOVIEBOX_UPSTREAM_URL not set".to_string(),
                checked_at: now,
            };
        };

        let started = Instant::now();
        for probe in ["/health", "/openapi.json"] {
            let url = format!("{}{}", base, probe);
            let req = self.apply_auth(self.client.get(&url));
            if let Ok(resp) = req.send().await {
                let code = resp.status().as_u16();
                if (200..400).contains(&code) {
                    return ProviderHealthRecord {
                        id: self.id().as_id().to_string(),
                        name: self.id().display_name().to_string(),
                        configured: true,
                        enabled: true,
                        healthy: true,
                        latency_ms: Some(started.elapsed().as_millis() as u64),
                        supported_media_types: self.capabilities().supported_media_types,
                        capabilities: self.capabilities(),
                        message: "MovieBox upstream reachable".to_string(),
                        checked_at: now,
                    };
                }
                if code == 401 || code == 403 {
                    return ProviderHealthRecord {
                        id: self.id().as_id().to_string(),
                        name: self.id().display_name().to_string(),
                        configured: true,
                        enabled: true,
                        healthy: false,
                        latency_ms: Some(started.elapsed().as_millis() as u64),
                        supported_media_types: self.capabilities().supported_media_types,
                        capabilities: self.capabilities(),
                        message: "MovieBox upstream requires authentication".to_string(),
                        checked_at: now,
                    };
                }
            }
        }

        ProviderHealthRecord {
            id: self.id().as_id().to_string(),
            name: self.id().display_name().to_string(),
            configured: true,
            enabled: true,
            healthy: false,
            latency_ms: Some(started.elapsed().as_millis() as u64),
            supported_media_types: self.capabilities().supported_media_types,
            capabilities: self.capabilities(),
            message: "MovieBox upstream unreachable".to_string(),
            checked_at: now,
        }
    }

    async fn search(&self, query: &str, page: usize) -> Result<Vec<CatalogItem>, ProviderError> {
        let base = self.base_url.as_ref().ok_or(ProviderError::NotConfigured)?;
        let url = format!("{}/search", base);
        let resp = self
            .apply_auth(
                self.client
                    .get(&url)
                    .query(&[("q", query), ("keyword", query), ("page", &page.to_string())]),
            )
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

        let mut results = Vec::new();
        for item in Self::extract_items(&json) {
            let id = item
                .get("subjectId")
                .or_else(|| item.get("id"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            let title = item
                .get("title")
                .or_else(|| item.get("name"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            if id.is_empty() || title.is_empty() {
                continue;
            }
            let release_year = item
                .get("releaseDate")
                .or_else(|| item.get("year"))
                .and_then(|v| v.as_str())
                .map(|s| s.chars().take(4).collect::<String>())
                .filter(|s| s.len() == 4);
            let subject_type = item.get("subjectType").and_then(|v| v.as_i64()).unwrap_or(1);
            let media_type = if subject_type == 2 { "SERIES" } else { "MOVIE" }.to_string();
            let poster_url = item
                .pointer("/cover/url")
                .or_else(|| item.get("poster"))
                .and_then(|v| v.as_str())
                .map(|s| s.to_string());

            results.push(CatalogItem {
                id,
                provider_id: self.id().as_id().to_string(),
                provider_name: self.id().display_name().to_string(),
                title,
                original_title: item
                    .get("originalTitle")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string()),
                release_year,
                media_type,
                poster_url,
                imdb_id: item
                    .get("imdbId")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string()),
            });
        }
        Ok(results)
    }

    async fn details(&self, id: &str) -> Result<MediaDetails, ProviderError> {
        let base = self.base_url.as_ref().ok_or(ProviderError::NotConfigured)?;
        let url = format!("{}/detail-v2/{}", base, id);
        let resp = self
            .apply_auth(self.client.get(&url))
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
        let subject = json.get("subject").unwrap_or(&json);
        let title = subject
            .get("title")
            .and_then(|v| v.as_str())
            .unwrap_or("Unknown")
            .to_string();
        let has_resource = subject
            .get("hasResource")
            .and_then(|v| v.as_bool())
            .unwrap_or(true);
        let media_type = if subject.get("subjectType").and_then(|v| v.as_i64()) == Some(2) {
            "SERIES"
        } else {
            "MOVIE"
        }
        .to_string();

        let episodes = json
            .get("episodes")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(|ep| {
                        Some(EpisodeSummary {
                            season: ep.get("season").and_then(|v| v.as_u64()).unwrap_or(1) as u32,
                            episode: ep.get("episode").and_then(|v| v.as_u64())? as u32,
                            title: ep.get("title").and_then(|v| v.as_str()).map(|s| s.to_string()),
                            id: ep.get("id").and_then(|v| v.as_str()).map(|s| s.to_string()),
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();

        Ok(MediaDetails {
            id: id.to_string(),
            provider_id: self.id().as_id().to_string(),
            provider_name: self.id().display_name().to_string(),
            title,
            original_title: subject
                .get("originalTitle")
                .and_then(|v| v.as_str())
                .map(|s| s.to_string()),
            release_year: subject
                .get("releaseDate")
                .and_then(|v| v.as_str())
                .map(|s| s.chars().take(4).collect()),
            media_type,
            overview: subject
                .get("description")
                .and_then(|v| v.as_str())
                .map(|s| s.to_string()),
            has_resource,
            imdb_id: subject
                .get("imdbId")
                .and_then(|v| v.as_str())
                .map(|s| s.to_string()),
            episodes,
        })
    }
}

#[async_trait]
impl ReleaseProvider for TuiMovieBoxProvider {
    async fn resolve_releases(
        &self,
        id: &str,
        _media_type: &str,
        season: u32,
        episode: u32,
    ) -> Result<ReleaseResult, ProviderError> {
        let base = self.base_url.as_ref().ok_or(ProviderError::NotConfigured)?;
        let url = format!("{}/play-info-v2/{}", base, id);
        let resp = self
            .apply_auth(
                self.client
                    .get(&url)
                    .query(&[("se", &season.to_string()), ("ep", &episode.to_string())]),
            )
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

        let raw_text = json.to_string();
        if looks_drm_protected(&raw_text) {
            return Ok(ReleaseResult {
                status: PlaybackStatus::DrmProtected,
                sources: vec![],
                subtitles: vec![],
                message: Some("Stream is DRM-protected and cannot be bypassed.".to_string()),
            });
        }

        let raw_streams = json
            .get("streams")
            .or_else(|| json.pointer("/data/streams"))
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();

        let subtitles: Vec<NormalizedSubtitle> = json
            .get("captions")
            .or_else(|| json.get("subtitles"))
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .enumerate()
                    .filter_map(|(idx, sub)| {
                        let sub_url = sub
                            .get("url")
                            .or_else(|| sub.get("uri"))
                            .and_then(|v| v.as_str())?
                            .trim()
                            .to_string();
                        let lang = sub
                            .get("lan")
                            .or_else(|| sub.get("language"))
                            .and_then(|v| v.as_str())
                            .unwrap_or("en")
                            .to_string();
                        let label = sub
                            .get("lanName")
                            .or_else(|| sub.get("label"))
                            .and_then(|v| v.as_str())
                            .unwrap_or(&lang)
                            .to_string();
                        Some(NormalizedSubtitle {
                            id: format!("tui_mb_sub_{}_{}", lang, idx),
                            language: lang,
                            label,
                            mime_type: detect_subtitle_mime(&sub_url).to_string(),
                            url: sub_url,
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();

        let mut sources = Vec::new();
        for (idx, s) in raw_streams.iter().enumerate() {
            let uri = match s.get("url").or_else(|| s.get("uri")).and_then(|v| v.as_str()) {
                Some(u) if !u.trim().is_empty() => u.trim().to_string(),
                _ => continue,
            };
            let format_hint = s.get("format").and_then(|v| v.as_str()).unwrap_or("");
            let quality = s
                .get("quality")
                .or_else(|| s.get("resolutions"))
                .and_then(|v| v.as_str())
                .unwrap_or("Auto");
            let lang = s.get("language").and_then(|v| v.as_str()).unwrap_or("Original");
            let headers: HashMap<String, String> = s
                .get("headers")
                .and_then(|v| v.as_object())
                .map(|obj| {
                    obj.iter()
                        .filter_map(|(k, v)| v.as_str().map(|sv| (k.clone(), sv.to_string())))
                        .collect()
                })
                .unwrap_or_default();
            let stream_id = s
                .get("id")
                .and_then(|v| v.as_str())
                .map(|v| v.to_string())
                .unwrap_or_else(|| format!("tui_mb_{}_{}", id, idx));

            if let Some(norm) = build_normalized_source(
                self.id().display_name(),
                self.id().as_id(),
                uri,
                format_hint,
                quality,
                lang,
                headers,
                subtitles.clone(),
                false,
                stream_id,
            ) {
                if norm.supported {
                    sources.push(norm);
                }
            }
        }

        if sources.is_empty() {
            return Ok(ReleaseResult {
                status: PlaybackStatus::NoStreamFound,
                sources: vec![],
                subtitles,
                message: Some("No playable direct streams returned by MovieBox upstream.".to_string()),
            });
        }

        Ok(ReleaseResult {
            status: PlaybackStatus::Available,
            sources,
            subtitles,
            message: None,
        })
    }
}

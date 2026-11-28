use std::collections::HashMap;
use std::time::Instant;

use async_trait::async_trait;
use chrono::Utc;
use reqwest::Client;
use serde_json::Value;

use crate::models::{
    CatalogItem, MediaDetails, NormalizedSubtitle, PlaybackStatus, ProviderCapabilities,
    ProviderError, ProviderHealthRecord, ProviderKind, ReleaseResult,
};
use crate::net::{build_normalized_source, detect_subtitle_mime, looks_drm_protected};
use crate::providers::{Provider, ReleaseProvider};

/// Headless Stremio HTTP Addon adapter modeled after `mesamirh/MovieBox-Tui`'s
/// `src/providers/addons` module.
///
/// Only accepts direct HTTP/HTTPS stream URLs (`url` field) from configured Stremio HTTP
/// addon endpoints (`TUI_STREMIO_ADDON_URLS`); strictly ignores `infoHash`/BitTorrent/magnet
/// entries because CineVault prefers direct CDN playback in Media3 with zero P2P/transcoding.
pub struct StremioAddonsProvider {
    client: Client,
    addon_urls: Vec<String>,
}

impl StremioAddonsProvider {
    pub fn new(client: Client, addon_urls: Vec<String>) -> Self {
        Self { client, addon_urls }
    }

    fn normalize_addon_base(raw: &str) -> String {
        raw.trim()
            .trim_end_matches("/manifest.json")
            .trim_end_matches('/')
            .to_string()
    }
}

#[async_trait]
impl Provider for StremioAddonsProvider {
    fn id(&self) -> ProviderKind {
        ProviderKind::Addons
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
        !self.addon_urls.is_empty()
    }

    async fn check_health(&self) -> ProviderHealthRecord {
        let now = Utc::now().to_rfc3339();
        if self.addon_urls.is_empty() {
            return ProviderHealthRecord {
                id: self.id().as_id().to_string(),
                name: self.id().display_name().to_string(),
                configured: false,
                enabled: false,
                healthy: false,
                latency_ms: None,
                supported_media_types: self.capabilities().supported_media_types,
                capabilities: self.capabilities(),
                message: "TUI_STREMIO_ADDON_URLS not set".to_string(),
                checked_at: now,
            };
        }

        let started = Instant::now();
        let mut healthy_count = 0usize;
        for addon in &self.addon_urls {
            let base = Self::normalize_addon_base(addon);
            if let Ok(resp) = self.client.get(format!("{}/manifest.json", base)).send().await {
                if resp.status().is_success() {
                    healthy_count += 1;
                }
            }
        }

        ProviderHealthRecord {
            id: self.id().as_id().to_string(),
            name: self.id().display_name().to_string(),
            configured: true,
            enabled: true,
            healthy: healthy_count > 0,
            latency_ms: Some(started.elapsed().as_millis() as u64),
            supported_media_types: self.capabilities().supported_media_types,
            capabilities: self.capabilities(),
            message: format!("{}/{} Stremio HTTP addons reachable", healthy_count, self.addon_urls.len()),
            checked_at: now,
        }
    }

    async fn search(&self, query: &str, _page: usize) -> Result<Vec<CatalogItem>, ProviderError> {
        if self.addon_urls.is_empty() {
            return Err(ProviderError::NotConfigured);
        }

        let encoded_query = url::form_urlencoded::byte_serialize(query.as_bytes()).collect::<String>();
        let mut items = Vec::new();
        for addon in &self.addon_urls {
            let base = Self::normalize_addon_base(addon);
            for (stremio_type, media_type) in [("movie", "MOVIE"), ("series", "SERIES")] {
                let url = format!("{}/catalog/{}/top/search={}.json", base, stremio_type, encoded_query);
                let Ok(resp) = self.client.get(&url).send().await else {
                    continue;
                };
                if !resp.status().is_success() {
                    continue;
                }
                let Ok(json) = resp.json::<Value>().await else {
                    continue;
                };
                if let Some(metas) = json.get("metas").and_then(|v| v.as_array()) {
                    for meta in metas.iter().take(12) {
                        let Some(id) = meta.get("id").and_then(|v| v.as_str()) else {
                            continue;
                        };
                        let Some(title) = meta.get("name").and_then(|v| v.as_str()) else {
                            continue;
                        };
                        items.push(CatalogItem {
                            id: id.to_string(),
                            provider_id: self.id().as_id().to_string(),
                            provider_name: self.id().display_name().to_string(),
                            title: title.to_string(),
                            original_title: None,
                            release_year: meta
                                .get("releaseInfo")
                                .and_then(|v| v.as_str())
                                .map(|s| s.chars().take(4).collect()),
                            media_type: media_type.to_string(),
                            poster_url: meta.get("poster").and_then(|v| v.as_str()).map(String::from),
                            imdb_id: if id.starts_with("tt") {
                                Some(id.to_string())
                            } else {
                                None
                            },
                        });
                    }
                }
            }
        }
        Ok(items)
    }

    async fn details(&self, id: &str) -> Result<MediaDetails, ProviderError> {
        if self.addon_urls.is_empty() {
            return Err(ProviderError::NotConfigured);
        }
        for addon in &self.addon_urls {
            let base = Self::normalize_addon_base(addon);
            for (stremio_type, media_type) in [("movie", "MOVIE"), ("series", "SERIES")] {
                let url = format!("{}/meta/{}/{}.json", base, stremio_type, id);
                let Ok(resp) = self.client.get(&url).send().await else {
                    continue;
                };
                if !resp.status().is_success() {
                    continue;
                }
                let Ok(json) = resp.json::<Value>().await else {
                    continue;
                };
                if let Some(meta) = json.get("meta") {
                    return Ok(MediaDetails {
                        id: id.to_string(),
                        provider_id: self.id().as_id().to_string(),
                        provider_name: self.id().display_name().to_string(),
                        title: meta
                            .get("name")
                            .and_then(|v| v.as_str())
                            .unwrap_or("Unknown")
                            .to_string(),
                        original_title: None,
                        release_year: meta
                            .get("releaseInfo")
                            .and_then(|v| v.as_str())
                            .map(|s| s.chars().take(4).collect()),
                        media_type: media_type.to_string(),
                        overview: meta.get("description").and_then(|v| v.as_str()).map(String::from),
                        has_resource: true,
                        imdb_id: if id.starts_with("tt") {
                            Some(id.to_string())
                        } else {
                            None
                        },
                        episodes: vec![],
                    });
                }
            }
        }
        Err(ProviderError::Upstream("No addon returned metadata for ID".to_string()))
    }
}

#[async_trait]
impl ReleaseProvider for StremioAddonsProvider {
    async fn resolve_releases(
        &self,
        id: &str,
        media_type: &str,
        season: u32,
        episode: u32,
    ) -> Result<ReleaseResult, ProviderError> {
        if self.addon_urls.is_empty() {
            return Err(ProviderError::NotConfigured);
        }

        let stremio_type = if media_type.eq_ignore_ascii_case("SERIES")
            || (media_type.eq_ignore_ascii_case("ANIME") && season > 0)
        {
            "series"
        } else {
            "movie"
        };
        let stream_id_param = if stremio_type == "series" && season > 0 && episode > 0 {
            format!("{}:{}:{}", id, season, episode)
        } else {
            id.to_string()
        };

        let mut sources = Vec::new();
        let mut all_subtitles = Vec::new();
        let mut saw_drm = false;

        for (addon_idx, addon) in self.addon_urls.iter().enumerate() {
            let base = Self::normalize_addon_base(addon);
            let url = format!("{}/stream/{}/{}.json", base, stremio_type, stream_id_param);
            let Ok(resp) = self.client.get(&url).send().await else {
                continue;
            };
            if !resp.status().is_success() {
                continue;
            }
            let Ok(json) = resp.json::<Value>().await else {
                continue;
            };
            if looks_drm_protected(&json.to_string()) {
                saw_drm = true;
                continue;
            }
            let Some(streams) = json.get("streams").and_then(|v| v.as_array()) else {
                continue;
            };
            for (idx, s) in streams.iter().enumerate() {
                // Only direct HTTP/HTTPS URLs; explicitly skip torrent infoHash entries
                let Some(uri) = s
                    .get("url")
                    .and_then(|v| v.as_str())
                    .map(|u| u.trim().to_string())
                    .filter(|u| !u.is_empty())
                else {
                    continue;
                };
                let label = s
                    .get("title")
                    .or_else(|| s.get("name"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("Auto");

                let headers: HashMap<String, String> = s
                    .pointer("/behaviorHints/proxyHeaders/request")
                    .and_then(|v| v.as_object())
                    .map(|m| {
                        m.iter()
                            .filter_map(|(k, v)| v.as_str().map(|sv| (k.clone(), sv.to_string())))
                            .collect()
                    })
                    .unwrap_or_default();

                let subs: Vec<NormalizedSubtitle> = s
                    .get("subtitles")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .enumerate()
                            .filter_map(|(si, sub)| {
                                let sub_url = sub.get("url").and_then(|v| v.as_str())?.trim().to_string();
                                let lang = sub.get("lang").and_then(|v| v.as_str()).unwrap_or("en").to_string();
                                Some(NormalizedSubtitle {
                                    id: format!("tui_addon_sub_{}_{}", lang, si),
                                    language: lang.clone(),
                                    label: lang,
                                    mime_type: detect_subtitle_mime(&sub_url).to_string(),
                                    url: sub_url,
                                })
                            })
                            .collect()
                    })
                    .unwrap_or_default();

                for sub in &subs {
                    if !all_subtitles.iter().any(|existing: &NormalizedSubtitle| existing.url == sub.url) {
                        all_subtitles.push(sub.clone());
                    }
                }

                if let Some(norm) = build_normalized_source(
                    self.id().display_name(),
                    self.id().as_id(),
                    uri,
                    "",
                    label,
                    "Original",
                    headers,
                    subs,
                    false,
                    format!("tui_addon_{}_{}", addon_idx, idx),
                ) {
                    if norm.supported {
                        sources.push(norm);
                    }
                }
            }
        }

        if sources.is_empty() {
            return Ok(ReleaseResult {
                status: if saw_drm {
                    PlaybackStatus::DrmProtected
                } else {
                    PlaybackStatus::NoStreamFound
                },
                sources: vec![],
                subtitles: all_subtitles,
                message: Some(if saw_drm {
                    "Only DRM-protected streams were found and rejected.".to_string()
                } else {
                    "No direct HTTP/HLS/DASH streams returned by configured Stremio addons.".to_string()
                }),
            });
        }

        Ok(ReleaseResult {
            status: PlaybackStatus::Available,
            sources,
            subtitles: all_subtitles,
            message: None,
        })
    }
}

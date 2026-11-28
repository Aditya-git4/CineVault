use std::collections::HashSet;
use std::sync::Arc;

use chrono::Utc;
use tokio::sync::Semaphore;

use crate::config::AppConfig;
use crate::models::{
    AvailabilityResponse, CatalogItem, MediaDetails, NormalizedStreamSource, NormalizedSubtitle,
    PlaybackStatus, ProviderError, ProviderHealthRecord, ProviderKind, TuiHealthResponse,
};
use crate::net::build_http_client;
use crate::providers::addons::StremioAddonsProvider;
use crate::providers::dramachi::DramachiProvider;
use crate::providers::fourkhdhub::FourKhdHubProvider;
use crate::providers::moviebox::TuiMovieBoxProvider;
use crate::providers::ReleaseProvider;

/// Headless multi-provider coordinator modeled after `mesamirh/MovieBox-Tui`'s `src/service.rs`.
///
/// Key invariants:
/// - Zero terminal rendering / local player spawning.
/// - Zero caching of signed / expiring stream URLs (always resolved fresh on demand).
/// - Strict concurrency semaphore to protect small EC2 instances (e.g. t3.small).
/// - Fault-isolated sub-providers: one failing provider never degrades others.
pub struct TuiProviderService {
    providers: Vec<Arc<dyn ReleaseProvider>>,
    semaphore: Arc<Semaphore>,
    max_concurrency: usize,
    timeout_ms: u64,
}

impl TuiProviderService {
    pub fn from_config(config: &AppConfig) -> Result<Self, reqwest::Error> {
        let client = build_http_client(config.request_timeout)?;
        let providers: Vec<Arc<dyn ReleaseProvider>> = vec![
            Arc::new(TuiMovieBoxProvider::new(
                client.clone(),
                config.moviebox_upstream_url.clone(),
                config.moviebox_auth_token.clone(),
            )),
            Arc::new(FourKhdHubProvider::new(
                client.clone(),
                config.fourkhdhub_upstream_url.clone(),
            )),
            Arc::new(DramachiProvider::new(
                client.clone(),
                config.dramachi_upstream_url.clone(),
            )),
            Arc::new(StremioAddonsProvider::new(
                client,
                config.stremio_addon_urls.clone(),
            )),
        ];

        Ok(Self {
            providers,
            semaphore: Arc::new(Semaphore::new(config.max_concurrency)),
            max_concurrency: config.max_concurrency,
            timeout_ms: config.request_timeout.as_millis() as u64,
        })
    }

    pub fn list_providers(&self) -> Vec<ProviderHealthRecord> {
        let now = Utc::now().to_rfc3339();
        self.providers
            .iter()
            .map(|p| ProviderHealthRecord {
                id: p.id().as_id().to_string(),
                name: p.id().display_name().to_string(),
                configured: p.is_configured(),
                enabled: p.is_configured(),
                healthy: false,
                latency_ms: None,
                supported_media_types: p.capabilities().supported_media_types,
                capabilities: p.capabilities(),
                message: if p.is_configured() {
                    "Configured (call /api/tui/health to probe upstream)".to_string()
                } else {
                    "Not configured".to_string()
                },
                checked_at: now.clone(),
            })
            .collect()
    }

    pub async fn check_health(&self) -> TuiHealthResponse {
        let _permit = self.semaphore.acquire().await.ok();
        let mut records = Vec::with_capacity(self.providers.len());
        for provider in &self.providers {
            records.push(provider.check_health().await);
        }

        let configured_count = records.iter().filter(|r| r.configured).count();
        let healthy_count = records.iter().filter(|r| r.healthy).count();
        let status = if healthy_count > 0 {
            "healthy"
        } else if configured_count > 0 {
            "degraded"
        } else {
            "unconfigured"
        };

        TuiHealthResponse {
            service: "cinevault-tui-provider".to_string(),
            status: status.to_string(),
            checked_at: Utc::now().to_rfc3339(),
            configured_provider_count: configured_count,
            healthy_provider_count: healthy_count,
            max_concurrency: self.max_concurrency,
            timeout_ms: self.timeout_ms,
            providers: records,
        }
    }

    pub async fn search(
        &self,
        query: &str,
        page: usize,
        provider_filter: Option<&str>,
    ) -> Vec<CatalogItem> {
        let _permit = match self.semaphore.acquire().await {
            Ok(p) => p,
            Err(_) => return vec![],
        };
        let mut items = Vec::new();
        for provider in &self.providers {
            if !provider.is_configured() {
                continue;
            }
            if let Some(filter) = provider_filter {
                if !matches_provider_filter(provider.id(), filter) {
                    continue;
                }
            }
            if let Ok(mut found) = provider.search(query, page).await {
                items.append(&mut found);
            }
        }
        items
    }

    pub async fn details(
        &self,
        id: &str,
        provider_filter: Option<&str>,
    ) -> Result<MediaDetails, ProviderError> {
        let _permit = self
            .semaphore
            .acquire()
            .await
            .map_err(|_| ProviderError::Upstream("Concurrency limiter closed".to_string()))?;

        let mut last_err = ProviderError::NotConfigured;
        for provider in &self.providers {
            if !provider.is_configured() {
                continue;
            }
            if let Some(filter) = provider_filter {
                if !matches_provider_filter(provider.id(), filter) {
                    continue;
                }
            }
            match provider.details(id).await {
                Ok(details) => return Ok(details),
                Err(err) => last_err = err,
            }
        }
        Err(last_err)
    }

    pub async fn resolve_media(
        &self,
        media_id: &str,
        explicit_id: Option<&str>,
        title: &str,
        year: Option<&str>,
        media_type: &str,
        season: u32,
        episode: u32,
        imdb_id: Option<&str>,
        provider_filter: Option<&str>,
        exclude_moviebox: bool,
    ) -> AvailabilityResponse {
        let _permit = match self.semaphore.acquire().await {
            Ok(p) => p,
            Err(_) => {
                return AvailabilityResponse {
                    media_id: media_id.to_string(),
                    status: PlaybackStatus::ProviderUnavailable,
                    provider: None,
                    sources: vec![],
                    subtitles: vec![],
                    matched_external_id: None,
                    message: "Service concurrency limiter unavailable.".to_string(),
                };
            }
        };

        let norm_type = media_type.trim().to_ascii_uppercase();
        let active: Vec<&Arc<dyn ReleaseProvider>> = self
            .providers
            .iter()
            .filter(|p| p.is_configured())
            .filter(|p| {
                if exclude_moviebox && p.id() == ProviderKind::MovieBox {
                    return false;
                }
                if let Some(filter) = provider_filter {
                    if !matches_provider_filter(p.id(), filter) {
                        return false;
                    }
                }
                p.capabilities()
                    .supported_media_types
                    .iter()
                    .any(|t| t.eq_ignore_ascii_case(&norm_type))
            })
            .collect();

        if active.is_empty() {
            return AvailabilityResponse {
                media_id: media_id.to_string(),
                status: PlaybackStatus::ProviderUnavailable,
                provider: None,
                sources: vec![],
                subtitles: vec![],
                matched_external_id: None,
                message: "No headless Rust sub-providers are configured for this media type."
                    .to_string(),
            };
        }

        let mut sources: Vec<NormalizedStreamSource> = Vec::new();
        let mut subtitles: Vec<NormalizedSubtitle> = Vec::new();
        let mut seen_uris: HashSet<String> = HashSet::new();
        let mut winning_provider: Option<String> = None;
        let mut matched_external_id: Option<String> = None;
        let mut saw_drm = false;
        let mut saw_auth = false;

        for provider in active {
            let target_id = if let Some(ext) = explicit_id.filter(|s| !s.trim().is_empty()) {
                Some(ext.trim().to_string())
            } else if provider.id() == ProviderKind::Addons && imdb_id.is_some() {
                imdb_id.map(|s| s.to_string())
            } else if !title.trim().is_empty() {
                find_unambiguous_match(provider.as_ref(), title, year, &norm_type).await
            } else {
                None
            };

            let Some(ext_id) = target_id else {
                continue;
            };

            match provider
                .resolve_releases(&ext_id, &norm_type, season, episode)
                .await
            {
                Ok(rel) => match rel.status {
                    PlaybackStatus::Available => {
                        for src in rel.sources {
                            if seen_uris.insert(src.uri.clone()) {
                                if winning_provider.is_none() {
                                    winning_provider = Some(src.provider.clone());
                                    matched_external_id = Some(ext_id.clone());
                                }
                                sources.push(src);
                            }
                        }
                        for sub in rel.subtitles {
                            if !subtitles.iter().any(|s| s.url == sub.url) {
                                subtitles.push(sub);
                            }
                        }
                    }
                    PlaybackStatus::DrmProtected => saw_drm = true,
                    PlaybackStatus::AuthenticationRequired => saw_auth = true,
                    _ => {}
                },
                Err(ProviderError::DrmProtected) => saw_drm = true,
                Err(ProviderError::AuthRequired) => saw_auth = true,
                Err(_) => {}
            }
        }

        if !sources.is_empty() {
            let label = winning_provider
                .clone()
                .unwrap_or_else(|| "MovieBox-TUI".to_string());
            return AvailabilityResponse {
                media_id: media_id.to_string(),
                status: PlaybackStatus::Available,
                provider: Some(label.clone()),
                sources,
                subtitles,
                matched_external_id,
                message: format!("Resolved fresh stream sources via {}", label),
            };
        }

        let (status, message) = if saw_drm {
            (
                PlaybackStatus::DrmProtected,
                "Matched upstream streams are DRM-protected and were rejected.".to_string(),
            )
        } else if saw_auth {
            (
                PlaybackStatus::AuthenticationRequired,
                "Upstream provider requires authentication.".to_string(),
            )
        } else {
            (
                PlaybackStatus::NoStreamFound,
                "No direct playable streams found across configured Rust sub-providers."
                    .to_string(),
            )
        };

        AvailabilityResponse {
            media_id: media_id.to_string(),
            status,
            provider: None,
            sources: vec![],
            subtitles,
            matched_external_id,
            message,
        }
    }
}

fn matches_provider_filter(kind: ProviderKind, filter: &str) -> bool {
    let f = filter.trim().to_ascii_lowercase();
    if f.is_empty() {
        return true;
    }
    let id = kind.as_id();
    id == f || id.strip_prefix("tui:") == Some(f.as_str())
}

fn normalize_title(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_alphanumeric() || c.is_whitespace())
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_ascii_lowercase()
}

async fn find_unambiguous_match(
    provider: &dyn ReleaseProvider,
    title: &str,
    year: Option<&str>,
    media_type: &str,
) -> Option<String> {
    let candidates = provider.search(title, 1).await.ok()?;
    let norm_target = normalize_title(title);
    let target_year = year.map(|y| y.trim()).filter(|y| y.len() == 4);

    let mut best: Option<(i32, String)> = None;
    for cand in candidates {
        if !cand.media_type.eq_ignore_ascii_case(media_type)
            && !(media_type == "ANIME"
                && (cand.media_type.eq_ignore_ascii_case("SERIES")
                    || cand.media_type.eq_ignore_ascii_case("MOVIE")))
        {
            continue;
        }
        let norm_cand = normalize_title(&cand.title);
        if norm_cand != norm_target {
            continue;
        }
        let mut score = 100;
        if let (Some(ty), Some(cy)) = (target_year, cand.release_year.as_deref()) {
            if ty == cy {
                score += 50;
            } else {
                continue;
            }
        }
        if best.as_ref().map(|(s, _)| score > *s).unwrap_or(true) {
            best = Some((score, cand.id));
        }
    }
    best.map(|(_, id)| id)
}

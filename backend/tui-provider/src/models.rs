use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use thiserror::Error;

/// Identifies each headless sub-provider modeled after MovieBox-Tui's `ProviderKind`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ProviderKind {
    MovieBox,
    FourKhdHub,
    Dramachi,
    Addons,
}

impl ProviderKind {
    pub fn as_id(&self) -> &'static str {
        match self {
            ProviderKind::MovieBox => "tui:moviebox",
            ProviderKind::FourKhdHub => "tui:fourkhdhub",
            ProviderKind::Dramachi => "tui:dramachi",
            ProviderKind::Addons => "tui:addons",
        }
    }

    pub fn display_name(&self) -> &'static str {
        match self {
            ProviderKind::MovieBox => "MovieBox-TUI (MovieBox)",
            ProviderKind::FourKhdHub => "MovieBox-TUI (4KHDHub)",
            ProviderKind::Dramachi => "MovieBox-TUI (Dramachi)",
            ProviderKind::Addons => "MovieBox-TUI (Stremio Addons)",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderCapabilities {
    pub search: bool,
    pub details: bool,
    pub releases: bool,
    pub supported_media_types: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CatalogItem {
    pub id: String,
    pub provider_id: String,
    pub provider_name: String,
    pub title: String,
    pub original_title: Option<String>,
    pub release_year: Option<String>,
    pub media_type: String,
    pub poster_url: Option<String>,
    pub imdb_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EpisodeSummary {
    pub season: u32,
    pub episode: u32,
    pub title: Option<String>,
    pub id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaDetails {
    pub id: String,
    pub provider_id: String,
    pub provider_name: String,
    pub title: String,
    pub original_title: Option<String>,
    pub release_year: Option<String>,
    pub media_type: String,
    pub overview: Option<String>,
    pub has_resource: bool,
    pub imdb_id: Option<String>,
    pub episodes: Vec<EpisodeSummary>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NormalizedSubtitle {
    pub id: String,
    pub language: String,
    pub label: String,
    pub url: String,
    pub mime_type: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NormalizedStreamSource {
    pub provider: String,
    pub source_provider_id: String,
    pub uri: String,
    pub format: String,
    pub mime_type: Option<String>,
    pub quality: String,
    pub height_px: u32,
    pub audio_language: String,
    pub headers: HashMap<String, String>,
    pub subtitles: Vec<NormalizedSubtitle>,
    pub is_drm_protected: bool,
    pub supported: bool,
    pub stream_id: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PlaybackStatus {
    Available,
    NoProviderMatch,
    NoStreamFound,
    AuthenticationRequired,
    DrmProtected,
    ProviderUnavailable,
    UnsupportedFormat,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReleaseResult {
    pub status: PlaybackStatus,
    pub sources: Vec<NormalizedStreamSource>,
    pub subtitles: Vec<NormalizedSubtitle>,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderHealthRecord {
    pub id: String,
    pub name: String,
    pub configured: bool,
    pub enabled: bool,
    pub healthy: bool,
    pub latency_ms: Option<u64>,
    pub supported_media_types: Vec<String>,
    pub capabilities: ProviderCapabilities,
    pub message: String,
    pub checked_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TuiHealthResponse {
    pub service: String,
    pub status: String,
    pub checked_at: String,
    pub configured_provider_count: usize,
    pub healthy_provider_count: usize,
    pub max_concurrency: usize,
    pub timeout_ms: u64,
    pub providers: Vec<ProviderHealthRecord>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AvailabilityResponse {
    pub media_id: String,
    pub status: PlaybackStatus,
    pub provider: Option<String>,
    pub sources: Vec<NormalizedStreamSource>,
    pub subtitles: Vec<NormalizedSubtitle>,
    pub matched_external_id: Option<String>,
    pub message: String,
}

#[derive(Debug, Error)]
pub enum ProviderError {
    #[error("provider is not configured")]
    NotConfigured,
    #[error("upstream authentication required")]
    AuthRequired,
    #[error("upstream content is DRM protected")]
    DrmProtected,
    #[error("upstream request failed: {0}")]
    Upstream(String),
    #[error("invalid response payload: {0}")]
    Parse(String),
}

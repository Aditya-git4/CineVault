pub mod addons;
pub mod dramachi;
pub mod fourkhdhub;
pub mod moviebox;

use async_trait::async_trait;

use crate::models::{
    CatalogItem, MediaDetails, ProviderCapabilities, ProviderError, ProviderHealthRecord,
    ProviderKind, ReleaseResult,
};

/// Decoupled asynchronous Provider trait modeled after `mesamirh/MovieBox-Tui`'s `Provider` trait,
/// with zero terminal UI or local media player coupling.
#[async_trait]
pub trait Provider: Send + Sync {
    fn id(&self) -> ProviderKind;
    fn capabilities(&self) -> ProviderCapabilities;
    fn is_configured(&self) -> bool;

    async fn check_health(&self) -> ProviderHealthRecord;
    async fn search(&self, query: &str, page: usize) -> Result<Vec<CatalogItem>, ProviderError>;
    async fn details(&self, id: &str) -> Result<MediaDetails, ProviderError>;
}

/// Decoupled asynchronous ReleaseProvider trait modeled after `mesamirh/MovieBox-Tui`'s
/// `ReleaseProvider` abstraction for on-demand stream source resolution (no expired URL caching).
#[async_trait]
pub trait ReleaseProvider: Provider {
    async fn resolve_releases(
        &self,
        id: &str,
        media_type: &str,
        season: u32,
        episode: u32,
    ) -> Result<ReleaseResult, ProviderError>;
}

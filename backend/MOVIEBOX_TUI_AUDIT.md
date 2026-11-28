# MovieBox-Tui Source Audit & Headless Extraction Report

**Target Repository:** `https://github.com/mesamirh/MovieBox-Tui`  
**License:** Dual-licensed under **MIT** (`LICENSE-MIT`) OR **Apache License 2.0** (`LICENSE-APACHE`)  
**Audit Goal:** Identify reusable headless provider and networking abstractions that can strengthen CineVault's multi-provider playback architecture without shipping a terminal UI or local media player launcher.

---

## 1. Repository Module Audit

| Path in `mesamirh/MovieBox-Tui` | Role in Upstream Repo | Reusable in CineVault Headless Service? | Decision & Rationale |
|---|---|---|---|
| `Cargo.toml` | Rust manifest (2024 edition, release LTO/strip profile, `mimalloc`, Ratatui/Crossterm TUI deps, HTTP/serde deps) | **Partially** (release profile & async HTTP/serde pattern only) | Created a minimal headless `backend/tui-provider/Cargo.toml` (Rust 2021 edition for wide toolchain support) using only `axum`, `tokio`, `reqwest (rustls-tls)`, `serde`, `subtle`, `url`, `tower-http`. Dropped all TUI, terminal, and desktop crates. |
| `src/providers/` | Core async `Provider` trait (`id()`, `capabilities()`, `search()`, `details()`) and `ReleaseProvider` trait for stream release resolution | **YES (Primary Extraction Target)** | Modeled directly in `backend/tui-provider/src/providers/mod.rs` as decoupled `Provider` + `ReleaseProvider` async traits. |
| `src/providers/moviebox/` | Primary MovieBox catalog & stream resolution provider | **YES (Optional / Deduplicated)** | Implemented in `providers/moviebox.rs` against configured `TUI_MOVIEBOX_UPSTREAM_URL`. CineVault's Node.js `PlaybackEngine` passes `excludeMovieBox=true` and deduplicates by URI whenever CineVault's primary `MovieBoxProvider` already succeeded. |
| `src/providers/fourkhdhub/` | High-bitrate 4K/1080p movie & series release provider | **YES (Opt-in)** | Implemented in `providers/fourkhdhub.rs` behind `TUI_FOURKHDHUB_UPSTREAM_URL` with strict DRM rejection and public-URL validation. |
| `src/providers/dramachi/` | Asian drama & series provider | **YES (Opt-in)** | Implemented in `providers/dramachi.rs` behind `TUI_DRAMACHI_UPSTREAM_URL`. |
| `src/providers/addons/` | Community Stremio HTTP addon catalog & stream aggregator | **YES (Direct HTTP/HLS only)** | Implemented in `providers/addons.rs` behind `TUI_STREMIO_ADDON_URLS`. Explicitly ignores `infoHash`/BitTorrent/magnet sources; accepts only direct HTTP/HLS/DASH URLs for Media3. |
| `src/service.rs` | Unified headless multi-provider coordinator (`MovieBoxService`), external captions, bounded poster fetching | **YES (Coordinator Pattern)** | Modeled in `backend/tui-provider/src/service.rs` (`TuiProviderService`) with concurrency semaphore (`tokio::sync::Semaphore`), fault-isolated probing, and zero caching of expiring stream URLs. |
| `src/models.rs` (`src/providers/models.rs`) | Shared catalog, media detail, episode, and stream data structures | **YES** | Normalized to CineVault's exact camelCase JSON schema in `backend/tui-provider/src/models.rs` (`CatalogItem`, `MediaDetails`, `NormalizedStreamSource`, `NormalizedSubtitle`, `PlaybackStatus`). |
| `src/net.rs` | HTTP networking utilities, timeouts, DNS/probe diagnostics | **YES (Hardened)** | Replaced with `backend/tui-provider/src/net.rs`: strict request/connect timeouts, `rustls-tls`, private/loopback/cloud-metadata IP rejection (`127.0.0.0/8`, `10.0.0.0/8`, `169.254.169.254`, etc.), and sensitive header stripping (`Authorization`, `Cookie`, `X-Internal-Token`). |
| `src/proxy.rs` | Local loopback stream relay & DASH `.mpd` manifest caching for desktop players | **NO (Excluded)** | Excluded intentionally. CineVault runs on a small EC2 instance (e.g. `t3.small`) and delivers direct CDN streams to Android Media3 without proxying or transcoding video bandwidth through EC2. |
| `src/player.rs` | Local desktop media player detection & CLI spawning (`mpv`, `VLC`, `IINA`) | **NO (Excluded)** | Excluded completely. Android Media3 handles all playback on-device. |
| `src/tui/` | Ratatui terminal rendering & keyboard input event loop | **NO (Excluded)** | Excluded completely. |
| `docs/providers.md`, `docs/architecture.md`, `docs/modules.md` | Architectural documentation describing trait separation (`Provider`, `ReleaseProvider`, `ProviderKind`, `ProviderCapabilities`) and decoupling TUI from `service.rs` | **Reference Only** | Guided the clean separation between CineVault's HTTP API (`main.rs`), headless coordinator (`service.rs`), and pluggable sub-providers (`providers/*.rs`). |
| `LICENSE-MIT`, `LICENSE-APACHE` | Dual MIT / Apache-2.0 license terms | **Preserved** | Included in `backend/tui-provider/LICENSE-MIT`, `backend/tui-provider/LICENSE-APACHE`, and `backend/tui-provider/NOTICE`, and copied into the runtime container image. |

---

## 2. New CineVault Internal Endpoints (`backend/tui-provider`)

All `/api/tui/*` endpoints are **new CineVault internal API endpoints** (not upstream MovieBox-Tui endpoints), accessible ONLY on Docker's private `cinevault_internal` bridge network and authenticated via `X-Internal-Token` (constant-time verified):

- `GET /healthz` — Minimal unauthenticated container liveness check (`{"status":"ok"}`).
- `GET /api/tui/health` — Probes all configured sub-providers and returns per-provider health, latency, capabilities, concurrency limit, and timeout configuration.
- `GET /api/tui/providers` — Lists registered sub-providers (`tui:moviebox`, `tui:fourkhdhub`, `tui:dramachi`, `tui:addons`) and capabilities without triggering upstream probes.
- `GET /api/tui/search?q=<title>&page=1&provider=<optional>` — Normalized catalog search across configured sub-providers.
- `GET /api/tui/details?id=<id>&provider=<optional>` — Normalized media metadata & episode summaries.
- `GET /api/tui/availability?mediaId=<id>&title=<title>&year=<yyyy>&mediaType=<MOVIE|SERIES|ANIME>&imdbId=<optional>&excludeMovieBox=<bool>` — Live availability probe without caching expired stream URLs.
- `GET /api/tui/sources?...&season=<n>&episode=<n>&excludeMovieBox=<bool>` — Fresh on-demand stream & subtitle resolution returning normalized CineVault JSON.

---

## 3. Dependency & Security Review (`backend/tui-provider/Cargo.toml`)

- **No TUI / GUI / shell-exec crates**: Zero `ratatui`, `crossterm`, `process::Command`, `ffmpeg`, `mpv`, or `vlc` bindings.
- **TLS**: Uses `reqwest` with `rustls-tls` (`default-features = false`) — avoids system OpenSSL CVEs and shrinks the runtime container.
- **Auth**: Uses `subtle::ConstantTimeEq` for constant-time comparison of `TUI_PROVIDER_INTERNAL_TOKEN`.
- **Resource bounds**: `tokio::sync::Semaphore` (`TUI_MAX_CONCURRENCY`, default 16), bounded `reqwest` timeouts (`TUI_REQUEST_TIMEOUT_MS`, default 8000ms), `tower_http::limit::RequestBodyLimitLayer` (64 KB), and Docker `mem_limit: 256m`.
- **Compliance**: Strict DRM rejection (`looks_drm_protected`) and HTTP 401/403 propagation (`AUTHENTICATION_REQUIRED`); never bypasses DRM or subscription walls.

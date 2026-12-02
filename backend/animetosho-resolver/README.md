# CineVault AnimeTosho DDL Resolver

Internal-only sidecar that turns AnimeTosho DDL mirror pages into direct,
range-capable video URLs for `PlaybackEngine` / ExoPlayer.

AnimeTosho itself is a release index. Its RSS feed links to free mirrors:

| Host | Gate | How the resolver handles it |
| --- | --- | --- |
| GoFile | `wt` token computed in JS | Headless Chromium captures the store URL, then falls back to an in-page `fetch('/contents/{id}')` |
| BuzzHeavier | Cloudflare JS challenge | Waits for the challenge to clear, then follows the download control |
| AkiraBox | Cloudflare Turnstile | Clicks download in a real browser and captures the signed file response |
| MultiUp | SPA mirror aggregator | Reads runtime mirror links and recursively resolves a supported host |

Only URLs actually observed in the page, in a network response, or returned by
a host API are ever returned. The sidecar never fabricates streams.

## Endpoints

All endpoints require `X-Internal-Token` matching
`ANIMETOSHO_RESOLVER_INTERNAL_TOKEN` (minimum 16 characters).

- `GET /` — readiness probe (no token; used by Docker healthcheck).
- `GET /api/animetosho/health` — browser/http-client status.
- `POST /api/animetosho/resolve` — `{ "host": "gofile", "url": "https://gofile.io/d/..." }`
  → `{ directUrl, mimeType, sizeBytes, headers }`.
- `GET /api/animetosho/fetch?url=...` — optional streaming proxy (SSRF-filtered).

### Generic web pipeline

The same browser and `curl_cffi` machinery also serves other DDL providers, so
they share one container instead of running a Chromium each:

- `POST /api/web/health` — browser/HTTP-client readiness (same shape as the
  AnimeTosho health check).
- `POST /api/web/http` — `{ url, referer?, warmMs?, maxChars? }` → fetches a URL
  from inside a warmed-up page context and returns
  `{ status, finalUrl, contentType, text }`. Used for JSON APIs and HTML episode
  pages that reject plain datacenter HTTP clients.
- `POST /api/web/resolve` — `{ url, referer?, clickDownload?, waitMs? }` opens a
  page, clicks the download/continue control, and returns the first verified
  direct MP4 **or** `#EXTM3U` HLS playlist
  (`{ directUrl, mimeType, kind, headers, sizeBytes }`).
- `GET /api/web/fetch?url=...&referer=...` — range-capable streaming proxy that
  forwards the media bytes to the player.

Cloudflare clearance cookies are cached per origin for 30 minutes so a
challenge solved on the search request is reused by episode and play-page
requests.

> **AnimePahe status (Dec 2026):** the provider code is present but disabled.
> Every live AnimePahe domain returns a Cloudflare managed challenge that the
> resolver cannot pass from a datacenter IP (`animepahe.pw`/`.com`), and
> `animepahe.ng`/`.ch` are unrelated WordPress SEO mirrors. Enable only after
> verifying a reachable official domain with
> `curl -H 'Accept: application/json' 'https://<domain>/api?m=search&q=frieren'`.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `ANIMETOSHO_RESOLVER_INTERNAL_TOKEN` | *(required)* | Shared secret, >= 16 chars |
| `ANIMETOSHO_RESOLVER_HEADLESS` | `true` | Run Chromium headless |
| `ANIMETOSHO_RESOLVER_NAV_TIMEOUT_MS` | `45000` | Page navigation timeout |
| `ANIMETOSHO_RESOLVER_SETTLE_MS` | `6000` | Wait for JS challenges/SPA hydration |
| `ANIMETOSHO_RESOLVER_MAX_CONCURRENCY` | `2` | Parallel browser resolutions |
| `ANIMETOSHO_RESOLVER_CACHE_SECONDS` | `600` | Direct-URL cache TTL |
| `ANIMETOSHO_RESOLVER_PROXY_URL` | *(empty)* | Optional explicit proxy |

## Deployment

The sidecar publishes no host port. It is designed to share the AniWorld VPN
network namespace so free-host rate limits and datacenter blocks do not apply:

```bash
docker compose -f docker-compose.ec2.yml --profile animetosho up -d --build
```

Backend configuration:

```env
ANIMETOSHO_PROVIDER_ENABLED=true
ANIMETOSHO_RESOLVER_BASE_URL=http://cinevault-aniworld-provider:8097
ANIMETOSHO_RESOLVER_INTERNAL_TOKEN=<same secret>
```

## Limitations

- These hosts are anti-bot gated, not paywalled. A DOM/selector change can break
  a host; the provider then falls through to the next mirror or the torrent
  bridge.
- Direct URLs are short-lived. The resolver caches them briefly and the backend
  re-resolves on every fresh playback request.
- Releases are often `.mkv` with HEVC/AV1. ExoPlayer support depends on the
  device codec; the provider prefers H.264 when scores are close.

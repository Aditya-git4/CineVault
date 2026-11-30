# CineVault AniWorld Provider

Internal sidecar that wraps the MIT-licensed
[`aniworld`](https://github.com/phoenixthrush/AniWorld-Downloader) package and
exposes it as a CineVault playback provider.

It resolves **real** stream URLs from AniWorld / SerienStream hosters (VOE,
Vidoza, Vidmoly, Filemoon, Doodstream) — no fabricated links, no scraping of
expired URLs.

## Endpoints

All endpoints require `X-Internal-Token`.

| Endpoint | Purpose |
|---|---|
| `GET /api/aniworld/health` | readiness + enabled sites/hosters |
| `GET /api/aniworld/search?q=&mediaType=ANIME` | title search → `externalId` (`aniworld_<slug>` / `sto_<slug>`) |
| `GET /api/aniworld/episodes?id=aniworld_<slug>` | seasons + episodes |
| `GET /api/aniworld/sources?id=...&season=1&episode=1&audio=dub` | hoster extraction with fallback |

## Configuration

| Variable | Default | Notes |
|---|---|---|
| `ANIWORLD_PROVIDER_INTERNAL_TOKEN` | — | **required**, ≥ 16 chars |
| `ANIWORLD_HOSTER_ORDER` | `Vidoza,Vidmoly,VOE,Filemoon,Doodstream` | tried left to right |
| `ANIWORLD_INCLUDE_MOVIES` | `false` | also probe MOVIE catalogue items |
| `ANIWORLD_SEARCH_CACHE_SECONDS` | `120` | search/episode cache |
| `ANIWORLD_SOURCE_CACHE_SECONDS` | `60` | keep short: stream URLs expire |
| `ANIWORLD_PROVIDER_DEV_NO_AUTH` | unset | local dev only, disables token check |

## Run locally (no Docker)

```bash
cd backend/aniworld-provider
python -m venv .venv && . .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -r requirements.txt
patchright install chromium
ANIWORLD_PROVIDER_DEV_NO_AUTH=1 uvicorn app:app --port 8095
```

Then point the backend at it:

```bash
ANIWORLD_PROVIDER_ENABLED=true
ANIWORLD_PROVIDER_BASE_URL=http://127.0.0.1:8095
ANIWORLD_PROVIDER_INTERNAL_TOKEN=local-dev-token-16chars
```

## Run in the stack

```bash
cd backend
docker compose -f docker-compose.ec2.yml --profile aniworld up -d --build
```

See [`docs/ANIWORLD_EC2_DEPLOY.md`](../../docs/ANIWORLD_EC2_DEPLOY.md) for the
full EC2 runbook.

## Why Chromium?

A few hosters gate extraction behind a browser challenge. `patchright` (a
Playwright fork, already an `aniworld` dependency) provides that. It is the
reason the image is ~1.5 GB; the JSON API alone would be ~200 MB.

## Scope

AniWorld = anime (and anime movies), SerienStream = series. Matching is
title-based with year tolerance; the provider never merges ambiguous hits.

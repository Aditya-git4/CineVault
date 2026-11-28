# CineVault Cloud Playback & Ingestion Backend

Consolidated Node.js 20 backend serving:
1. **Multi-provider Playback Engine** (`/api/playback/*`):
   - **MovieBox** (`moviebox-internal-api` + `Moviebox-API2`/`faisaljs` route compatibility)
   - **MX Player** (`mxplayer-api` — HLS & DASH non-DRM only; DRM/entitlement rejected strictly)
   - **AniFlow** (`AniFlow-API` — Anime HLS via AniList & MAL IDs with `#EXTM3U` verification)
   - **HiAnime** (`HiAnime-API` — optional fallback, disabled by default unless `HIANIME_ENABLED=true`)
2. **Supplementary Metadata Enrichment** (`/api/metadata/enrich/:mediaId`):
   - Jikan v4 (MAL ID bridging + anime episode listings) & StreamX (artwork/logos) — metadata only.
3. **Resumable Cloud Firestore Catalogue Ingestion** (`/sync/*`).

## Quick Local / Docker Deployment

```bash
cp .env.example .env
# Fill MOVIEBOX_BASE_URL, MXPLAYER_BASE_URL, ANIFLOW_BASE_URL, TMDB_READ_TOKEN, etc.
docker compose up -d --build
curl http://localhost:8080/api/playback/health
```

## Google Cloud Run Deployment

```bash
gcloud run deploy cinevault-backend \
  --source . \
  --region us-central1 \
  --allow-unauthenticated \
  --set-env-vars "FIRESTORE_DATABASE_ID=ai-studio-android-cinevaul-6c62e230-52e4-4a36-adad-a37e165a878c,MOVIEBOX_BASE_URL=https://your-moviebox-server,ANIFLOW_BASE_URL=https://your-aniflow-server,MXPLAYER_BASE_URL=https://your-mxplayer-server"
```

After deploying, paste the resulting HTTPS URL into the CineVault Android app under **Server → Cloud Playback API URL** and tap **Test Connection**.

## Verification Tests

```bash
npm test
```

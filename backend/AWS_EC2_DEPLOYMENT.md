# CineVault AWS EC2 Production Deployment Guide

> **Target Machine:** AWS EC2 **`m7i-flex.large`** (2 vCPU, 8 GB RAM, 20 GB `gp3`, AMD64)
> **Operating System:** **Ubuntu 26.04.1 LTS** in **`ap-south-1`**
> **Pre-installed Runtime:** **Docker Engine** and **Docker Compose v2** are already installed — **do not reinstall Docker**.
> **Initial HTTPS Method:** **Cloudflare Quick Tunnel** (`--profile quick-tunnel`) — **no domain and no Cloudflare account required**.
> **Transcoding Policy:** **Zero video transcoding** runs on EC2. Android Media3 streams directly from resolved CDN URLs.

---

## 1. Architecture & Compose Profiles

CineVault keeps its cloud catalogue and personal user data in **Firebase Firestore** and runs its playback coordinator + optional upstream services on your EC2 host using Docker Compose profiles:

| Service | Compose Profile | Internal Port | Public Host Ports | Purpose |
| :--- | :--- | :---: | :---: | :--- |
| **`cinevault-backend`** | *(default / always on)* | `8080` | **None** | Node.js 26 Active LTS API (`/health`, `/api/playback/*`, `/sync/*`), Firebase Admin auth, rate limiting, provider health monitoring |
| **`cloudflared`** | `quick-tunnel` | — | **None** | Initial temporary HTTPS endpoint (`https://<random>.trycloudflare.com`) forwarding privately to `http://cinevault-backend:8080` |
| **`caddy`** | `domain-tls` *(optional)* | 80 / 443 | `80`, `443` *(only when enabled)* | Optional custom-domain Let's Encrypt HTTPS reverse proxy; **never starts** in Quick Tunnel mode |
| **`moviebox-api`** | `moviebox` *(optional)* | `8000` | **None** | Separate FastAPI upstream built from [`solo12345689/moviebox-internal-api`](https://github.com/solo12345689/moviebox-internal-api) |
| **`cinevault-tui-provider`** | `tui` *(optional)* | `8090` | **None** | Headless Rust provider (`MovieBox-Tui` trait architecture); refuses startup if `TUI_PROVIDER_INTERNAL_TOKEN` is missing or `< 16` chars |

### Security Invariants
- Application ports **`8080`**, **`8090`**, and **`8000`** are attached only to the private `cinevault_internal` Docker bridge and are **never** published to the host or internet.
- In Quick Tunnel mode, **zero inbound application ports** need to be opened on EC2 — only outbound HTTPS from `cloudflared` to Cloudflare's edge is used.
- **Quick Tunnel URLs are temporary and publicly reachable.** Keep `REQUIRE_PLAYBACK_AUTH=true` in `.env` so `GET /api/playback/sources/*` strictly enforces Firebase ID token authentication and per-client rate limiting (`429` + `Retry-After`).
- Public catalogue/availability checks (`/health`, `/api/playback/health`, `/api/playback/providers`, `/api/playback/availability/*`, `/api/playback/series/*`, `/api/playback/episodes/*`) remain available for browsing and Guest Mode.
- Ingestion controls (`/sync/trigger`, `/sync/pause`, `/sync/cancel`) remain restricted to `OWNER_EMAIL`, and `/sync/scheduled` requires `X-Scheduler-Secret`.
- Wildcard CORS (`*`) is disabled; `CORS_ALLOWED_ORIGINS` stays empty for native Android.
- Firebase Admin credentials live at `/opt/cinevault/backend/secrets/firebase-admin.json` (gitignored and dockerignored) and mount **read-only** into `/run/secrets/firebase-admin.json`.

---

## 2. EC2 Firewall & Security Group (Quick Tunnel Mode)

Because Cloudflare Quick Tunnel opens an **outbound** tunnel from `cinevault-cloudflared`, your AWS Security Group (`ap-south-1`) only needs:

| Direction | Port | Source / Destination | Purpose |
| :--- | :---: | :--- | :--- |
| Inbound | `22` (TCP) | Your IP only (`/32`) | SSH administration |
| Outbound | All (or `443` TCP/UDP) | `0.0.0.0/0` | Docker image pulls, Firebase, TMDB/AniList, Quick Tunnel |

*(Only open inbound `80` and `443` later if you switch to `--profile domain-tls` with Caddy. Never open `8080`, `8090`, or `8000`.)*

Verify Docker and Compose v2 on your Ubuntu 26.04.1 LTS host (do not reinstall Docker, and do not add swap on this 8 GB RAM host):

```bash
docker --version
docker compose version
```

Optional host firewall (`ufw`) for Quick Tunnel mode:

```bash
sudo ufw allow 22/tcp
sudo ufw --force enable
sudo ufw status verbose
```

---

## 3. Clone CineVault & Place Firebase Admin Credentials

### 3.1 Clone the Repository
```bash
sudo mkdir -p /opt/cinevault
sudo chown -R "$USER:$USER" /opt/cinevault
git clone https://github.com/Aditya-git4/CineVault.git /opt/cinevault
cd /opt/cinevault/backend
```

### 3.2 Place the Firebase Admin Service Account Key (Read-Only Mount)
1. In **Firebase Console → Project Settings → Service Accounts**, click **Generate new private key** to download the JSON key.
2. Create the gitignored/dockerignored secrets folder on EC2:
   ```bash
   mkdir -p /opt/cinevault/backend/secrets
   chmod 700 /opt/cinevault/backend/secrets
   ```
3. Upload the JSON file from your local workstation:
   ```bash
   scp -i ~/.ssh/your-ec2-key.pem ./firebase-admin-key.json ubuntu@<EC2_IP>:/tmp/firebase-admin.json
   ```
4. Move and lock permissions on EC2 so the non-root `node` user (`uid 1000`) inside `cinevault-backend` can read it read-only:
   ```bash
   sudo mv /tmp/firebase-admin.json /opt/cinevault/backend/secrets/firebase-admin.json
   sudo chown 1000:1000 /opt/cinevault/backend/secrets/firebase-admin.json
   sudo chmod 400 /opt/cinevault/backend/secrets/firebase-admin.json
   ls -la /opt/cinevault/backend/secrets/firebase-admin.json
   ```

> **Bind-Mount Safety:** `docker-compose.ec2.yml` mounts `/opt/cinevault/backend/secrets/firebase-admin.json` with `read_only: true` and `bind.create_host_path: false`. This allows `docker compose -f docker-compose.ec2.yml config` to succeed before setup, while strictly requiring the real JSON file when `cinevault-backend` actually starts (preventing Docker from silently creating an empty directory).

---

## 4. Configure `/opt/cinevault/backend/.env`

```bash
cd /opt/cinevault/backend
cp env.ec2.example .env
chmod 600 .env
```

Generate strong secrets:
```bash
echo "SCHEDULER_SECRET=$(openssl rand -hex 32)"
echo "TUI_PROVIDER_INTERNAL_TOKEN=$(openssl rand -hex 32)"
```

Edit `/opt/cinevault/backend/.env` (`nano .env`):
- Leave `CINEVAULT_DOMAIN=` and `CINEVAULT_TLS_EMAIL=` **blank** for Quick Tunnel mode.
- Set your real Firebase & metadata values:
  - `FIREBASE_PROJECT_ID=<your-firebase-project-id>`
  - `FIRESTORE_DATABASE_ID=ai-studio-android-cinevaul-6c62e230-52e4-4a36-adad-a37e165a878c`
  - `FIREBASE_SA_HOST_PATH=/opt/cinevault/backend/secrets/firebase-admin.json`
  - `GOOGLE_APPLICATION_CREDENTIALS=/run/secrets/firebase-admin.json`
  - `OWNER_EMAIL=jaiswaladitya880@gmail.com`
  - `SCHEDULER_SECRET=<64-char hex>`
  - `TMDB_READ_TOKEN=<your-tmdb-v4-read-token>` (or `TMDB_API_KEY`)
- Keep `REQUIRE_PLAYBACK_AUTH=true` and `CORS_ALLOWED_ORIGINS=` (empty).
- Leave `MOVIEBOX_BASE_URL=` blank until Step 6.1 is running.

---

## 5. Initial Deployment Workflow — Cloudflare Quick Tunnel

Validate the Compose configuration first (confirming zero errors without `CINEVAULT_DOMAIN`):

```bash
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml config --quiet
docker compose -f docker-compose.ec2.yml --profile quick-tunnel config --quiet
```

Build and start `cinevault-backend` + `cloudflared` (Caddy will **not** start):

```bash
docker compose -f docker-compose.ec2.yml --profile quick-tunnel up -d --build
```

### 5.1 Retrieve the Generated Quick Tunnel HTTPS URL
Inspect `cloudflared` logs to get your temporary `trycloudflare.com` HTTPS URL:

```bash
docker compose -f docker-compose.ec2.yml --profile quick-tunnel logs -f cloudflared
```

Or extract the URL directly:

```bash
docker compose -f docker-compose.ec2.yml --profile quick-tunnel logs cloudflared \
  | grep -Eo 'https://[a-zA-Z0-9-]+\.trycloudflare\.com' | tail -n 1
```

> **Important:** A Cloudflare Quick Tunnel URL changes whenever the `cinevault-cloudflared` container restarts. When it changes, update the Cloud Playback API URL in CineVault's Android **Server** tab.

### 5.2 Verify Security, Firebase Admin & Quick Tunnel HTTPS
Replace `TUNNEL_URL` with the URL printed above:

```bash
export TUNNEL_URL="https://<your-generated-subdomain>.trycloudflare.com"

# 1. Verify NO internal ports (8080, 8090, 8000) are bound on the host
sudo ss -tulpn | grep -E ':(8080|8090|8000)\b' || echo "Confirmed: no internal ports published"

# 2. Verify backend health and Firebase Admin connected status (`firebaseReady: true`, `firebase.mode: "connected"`)
curl -fsS "$TUNNEL_URL/health" | jq .

# 3. Verify playback health & registered providers (includes moviebox, mxplayer, aniflow, hianime, tui)
curl -fsS "$TUNNEL_URL/api/playback/health" | jq .
curl -fsS "$TUNNEL_URL/api/playback/providers" | jq .

# 4. Verify unauthenticated source resolution fails closed with HTTP 401
curl -i "$TUNNEL_URL/api/playback/sources/tmdb_movie_27205?title=Inception&mediaType=MOVIE"

# 5. Verify wildcard CORS is NOT returned for untrusted origins
curl -i -H "Origin: https://untrusted.example" "$TUNNEL_URL/health" | grep -i access-control || echo "Confirmed: no wildcard CORS"
```

### 5.3 Connect the CineVault Android App
1. Open **CineVault** on Android and sign in with **Google Sign-In** (required for `/api/playback/sources/*` — the app automatically attaches and refreshes your Firebase ID token).
2. Open the **Server** tab, enter `https://<your-generated-subdomain>.trycloudflare.com` under **Cloud Playback API & Ingestion Worker URL**, and tap **Save & Test Connection**.
3. Confirm **Backend Reachable** and `firebaseReady: true`.

---

## 6. Optional Playback Providers

### 6.1 MovieBox FastAPI Upstream (`--profile moviebox`, internal port `8000`)
CineVault's Node coordinator does **not** bundle the third-party MovieBox upstream code. To run `solo12345689/moviebox-internal-api` privately on `cinevault_internal`:

1. Clone the upstream repository on EC2:
   ```bash
   sudo mkdir -p /opt/moviebox-internal-api
   sudo chown -R "$USER:$USER" /opt/moviebox-internal-api
   git clone https://github.com/solo12345689/moviebox-internal-api.git /opt/moviebox-internal-api
   ```
2. Set in `/opt/cinevault/backend/.env`:
   ```env
   MOVIEBOX_REPO_PATH=/opt/moviebox-internal-api
   MOVIEBOX_DOCKERFILE_PATH=/opt/cinevault/backend/moviebox-upstream/Dockerfile
   MOVIEBOX_BASE_URL=http://moviebox-api:8000
   ```
   *(Only set `MOVIEBOX_BASE_URL=http://moviebox-api:8000` after cloning and enabling `--profile moviebox`.)*
3. Validate and start alongside Quick Tunnel:
   ```bash
   cd /opt/cinevault/backend
   docker compose -f docker-compose.ec2.yml --profile quick-tunnel --profile moviebox config --quiet
   docker compose -f docker-compose.ec2.yml --profile quick-tunnel --profile moviebox up -d --build
   ```

### 6.2 Optional Headless Rust TUI Provider (`--profile tui`, internal port `8090`)
Disabled by default. The Rust service **refuses startup** if `TUI_PROVIDER_INTERNAL_TOKEN` is missing or shorter than 16 characters.

1. Set in `/opt/cinevault/backend/.env`:
   ```env
   TUI_PROVIDER_ENABLED=true
   TUI_PROVIDER_BASE_URL=http://cinevault-tui-provider:8090
   TUI_PROVIDER_INTERNAL_TOKEN=<64-char hex from openssl rand -hex 32>
   # Configure at least one real upstream endpoint you operate:
   TUI_MOVIEBOX_UPSTREAM_URL=
   TUI_FOURKHDHUB_UPSTREAM_URL=
   TUI_DRAMACHI_UPSTREAM_URL=
   TUI_STREMIO_ADDON_URLS=
   ```
2. Validate and start:
   ```bash
   cd /opt/cinevault/backend
   docker compose -f docker-compose.ec2.yml --profile quick-tunnel --profile tui config --quiet
   docker compose -f docker-compose.ec2.yml --profile quick-tunnel --profile tui up -d --build
   ```
   *(Combine `--profile quick-tunnel --profile moviebox --profile tui` to run all three together.)*

### 6.3 Other External Upstreams (MX Player, AniFlow, HiAnime)
Not bundled in this repository. Leave `MXPLAYER_BASE_URL`, `ANIFLOW_BASE_URL`, and `HIANIME_BASE_URL` blank unless you host separate upstream services.

### 6.4 Authorized Personal Media Server (Jellyfin) & User-Owned Streams
CineVault supports two strictly separated, authorized personal playback modes with **zero EC2 video transcoding** (Android Media3 connects directly to your stream URL):

1. **User-Owned MP4 / HLS / DASH Streams** (`/api/personal-media/*`, Firebase Auth required):
   - Always available when Firebase Admin is connected.
   - Add and play your own authorized MP4, HLS (`.m3u8`), or DASH (`.mpd`) streams from the Android **Library → Personal** tab.
   - Loopback, cloud metadata (`169.254.169.254`), and private LAN URLs are blocked by default (`PERSONAL_MEDIA_ALLOW_PRIVATE_URLS=false`).
2. **Optional Self-Hosted Jellyfin Server**:
   - Set in `/opt/cinevault/backend/.env`:
     ```env
     JELLYFIN_BASE_URL=https://jellyfin.yourdomain.com
     JELLYFIN_API_KEY=<jellyfin-api-key>
     JELLYFIN_USER_ID=<optional-user-id>
     ```
   - Restart `cinevault-backend` — Jellyfin automatically matches your owned Movies, TV Episodes, and Anime and appears in `/api/playback/providers` and **Library → Personal**.

---

## 7. Optional Future Upgrade — Custom Domain with Caddy (`--profile domain-tls`)

Once you purchase a domain and point its DNS `A` record (`api.yourdomain.com`) to your EC2 Elastic IP:
1. Open inbound ports `80` (TCP) and `443` (TCP + UDP) in your AWS Security Group and `ufw`.
2. Set `CINEVAULT_DOMAIN=api.yourdomain.com` and `CINEVAULT_TLS_EMAIL=you@yourdomain.com` in `/opt/cinevault/backend/.env`.
3. Stop Quick Tunnel and start Caddy:
   ```bash
   cd /opt/cinevault/backend
   docker compose -f docker-compose.ec2.yml --profile quick-tunnel down
   docker compose -f docker-compose.ec2.yml --profile domain-tls up -d --build
   ```

---

## 8. EC2 `m7i-flex.large` Resource Sizing, Updates & Rollback

### Hardware Fit (`m7i-flex.large`: 2 vCPU, 8 GB RAM, 20 GB `gp3`, Ubuntu 26.04.1 LTS)
- **RAM footprint:** `cinevault-backend` (~120–250 MB) + `cloudflared` (~35–60 MB) uses **< 5% of 8 GB RAM**, leaving generous headroom for in-memory TMDB/AniList catalogue caching (5 min TTL, capped at 500 entries) and optional upstream containers without swap.
- **CPU & Disk:** Because **zero video transcoding** and **zero video file storage** run on EC2, 2 vCPU and 20 GB `gp3` are more than sufficient. Periodically prune unused Docker build layers (`docker image prune -f`) to keep disk usage well under 50%.
- **Network & Direct Delivery:** Video bytes stream directly from authorized CDNs or your personal server to Android Media3, so EC2 egress stays minimal (JSON metadata + stream manifests only).

### Update & Verify After Pushing to `main`

```bash
# Pull updates from GitHub main and rebuild
cd /opt/cinevault
git fetch origin main && git pull --ff-only origin main
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml --profile quick-tunnel up -d --build

# Verify new catalogue and personal media APIs are live
export TUNNEL_URL="$(docker compose -f docker-compose.ec2.yml --profile quick-tunnel logs cloudflared | grep -Eo 'https://[a-zA-Z0-9-]+\.trycloudflare\.com' | tail -n 1)"
echo "Quick Tunnel URL: $TUNNEL_URL"
curl -fsS "$TUNNEL_URL/health" | jq '{status, firebaseReady, catalogueApi, personalMediaApi, metadataProviders}'
curl -fsS "$TUNNEL_URL/api/catalogue/home?category=ALL" | jq '{category, tmdbConfigured, shelves: (.shelves | map({id, title, count: (.items | length)}))}'

# Tail logs
docker compose -f docker-compose.ec2.yml --profile quick-tunnel logs -f --tail=100

# Rollback to a previous commit if anything regresses
cd /opt/cinevault
git log --oneline -n 5
git checkout <PREVIOUS_SHA>
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml --profile quick-tunnel up -d --build
```

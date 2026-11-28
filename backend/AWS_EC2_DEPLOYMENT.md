# CineVault AWS EC2 Production Deployment Guide

> **Verified Target Machine:** AWS EC2 **`m7i-flex.large`** (2 vCPU, 8 GB RAM, 20 GB `gp3` EBS, AMD64)
> **OS:** **Ubuntu 26.04.1 LTS** in **`ap-south-1`** (Mumbai)
> **Pre-installed Runtime:** **Docker Engine** and **Docker Compose v2** are already installed on this host — **do not reinstall Docker**.
> **Transcoding Policy:** **Zero video transcoding** runs on EC2. Android Media3 streams directly from resolved HLS/DASH/MP4 CDN URLs.

---

## 1. Architecture & Component Separation

CineVault keeps its **cloud catalogue & user data** in Firebase Firestore while hosting its **playback coordinator and optional upstream services** on your EC2 host:

| Component | Container / Host | Internal Port | Public Port? | Required? | Purpose |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **Caddy Reverse Proxy** | `cinevault-caddy` | 80 / 443 | **Yes (`80`, `443`)** | **Yes** | Automatic Let's Encrypt HTTPS, TLS termination, scrubbed access logs |
| **CineVault Node Coordinator** | `cinevault-backend` | `8080` | **NO** | **Yes** | Node 26 Active LTS API (`/health`, `/api/playback/*`, `/sync/*`), Firebase Admin verification, rate limiting, provider health monitoring |
| **MovieBox FastAPI Upstream** | `cinevault-moviebox-api` | `8000` | **NO** | Optional (`--profile moviebox`) | Separate third-party upstream from [`solo12345689/moviebox-internal-api`](https://github.com/solo12345689/moviebox-internal-api). Distinct from CineVault's Node coordinator. |
| **Headless Rust TUI Provider** | `cinevault-tui-provider` | `8090` | **NO** | Optional (`--profile tui`) | Headless Rust provider inspired by `MovieBox-Tui` traits; disabled by default; requires `TUI_PROVIDER_INTERNAL_TOKEN` |
| **External Upstreams (MX Player / AniFlow / HiAnime / TUI sub-providers)** | Deployed separately | N/A | N/A | Optional | Not bundled in this repo; leave their `*_BASE_URL` env vars empty unless you host real upstream endpoints |

### Security & Networking Invariants
- **Only Caddy** exposes ports `80` and `443` to the public internet.
- Internal ports **`8080`**, **`8090`**, and **`8000`** are attached only to the private Docker bridge network `cinevault_internal` and are **never** published to the host or internet.
- **No wildcard CORS (`*`)** in production (`CORS_ALLOWED_ORIGINS` is blank by default for native Android).
- **`GET /api/playback/sources/*` requires a valid Firebase ID token** (`Authorization: Bearer <token>`) and is rate-limited per client.
- Public catalogue & availability endpoints (`/health`, `/api/playback/health`, `/api/playback/providers`, `/api/playback/availability/*`, `/api/playback/series/*`, `/api/playback/episodes/*`) remain accessible for browsing and Guest Mode.
- Ingestion endpoints (`/sync/trigger`, `/sync/pause`, `/sync/cancel`) remain restricted to the verified owner email (`OWNER_EMAIL`), and `/sync/scheduled` requires `X-Scheduler-Secret`.
- **Firebase Admin service-account JSON** is stored **outside** the Git repository and Docker build contexts at `/etc/cinevault/secrets/firebase-admin.json` (`chmod 600`) and mounted **read-only** into `cinevault-backend` at `/run/secrets/firebase-admin.json`.
- Temporary stream URLs, bearer tokens, and internal tokens are **never** written to Firestore or Caddy access logs.

---

## 2. AWS Security Group & Ubuntu Firewall (`ufw`)

### AWS EC2 Security Group Inbound Rules (`ap-south-1`)
Allow **only** the following inbound ports on your `m7i-flex.large` instance:

| Type | Port | Source | Reason |
| :--- | :---: | :--- | :--- |
| SSH | `22` | Your IP only (`/32`) | Server administration |
| HTTP | `80` | `0.0.0.0/0` | Let's Encrypt ACME HTTP-01 challenge + HTTPS redirect |
| HTTPS | `443` (TCP & UDP) | `0.0.0.0/0` | Caddy HTTPS API endpoint (HTTP/2 & HTTP/3) |

**Never** open ports `8080`, `8090`, or `8000` in the AWS Security Group or `ufw`.

### Verify Docker & Configure Host Firewall
SSH into your Ubuntu 26.04.1 LTS instance and confirm Docker + Compose v2 are working:

```bash
docker --version
docker compose version
```

Enable `ufw` for SSH, HTTP, and HTTPS:

```bash
sudo ufw allow 22/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw allow 443/udp
sudo ufw --force enable
sudo ufw status verbose
```

*(With 8 GB RAM on `m7i-flex.large` and zero transcoding, a swapfile is not required for this stack.)*

---

## 3. DNS Record Setup

Create an **A** record at your DNS provider pointing your API subdomain to your EC2 Elastic IP:

```text
Type: A
Host: api.yourdomain.com
Value: <YOUR_EC2_ELASTIC_IP>
TTL: 300
```

Wait until DNS propagates before starting Caddy so Let's Encrypt issuance succeeds on the first try:

```bash
dig +short api.yourdomain.com
```

---

## 4. Clone CineVault & Place Firebase Admin Credentials Outside Git

### 4.1 Clone the Repository
```bash
sudo mkdir -p /opt/cinevault
sudo chown -R "$USER:$USER" /opt/cinevault
git clone https://github.com/Aditya-git4/CineVault.git /opt/cinevault
cd /opt/cinevault/backend
```

### 4.2 Place the Firebase Admin Service Account Key Safely
1. In **Firebase Console → Project Settings → Service Accounts**, click **Generate new private key** to download the JSON key for your Firebase project.
2. Upload it from your local machine to your EC2 instance outside the repo:

```bash
# Run on EC2 first to create the root-owned secrets directory
sudo mkdir -p /etc/cinevault/secrets
sudo chmod 700 /etc/cinevault/secrets
```

```bash
# Run from your LOCAL workstation (replace key path and EC2 IP)
scp -i ~/.ssh/your-ec2-key.pem ./firebase-admin-key.json ubuntu@<EC2_IP>:/tmp/firebase-admin.json
```

```bash
# Run on EC2 to lock permissions so the container's non-root `node` user (uid 1000) can read it read-only
sudo mv /tmp/firebase-admin.json /etc/cinevault/secrets/firebase-admin.json
sudo chown 1000:1000 /etc/cinevault/secrets/firebase-admin.json
sudo chmod 400 /etc/cinevault/secrets/firebase-admin.json
ls -la /etc/cinevault/secrets/firebase-admin.json
```

> **Note:** Because `cinevault-backend` runs as the non-root `node` user (`uid 1000`) inside `node:26-slim`, `chown 1000:1000` + `chmod 400` ensures the backend can read `/run/secrets/firebase-admin.json` while keeping the file unreadable by other host users and strictly outside `/opt/cinevault`.

---

## 5. Configure `/opt/cinevault/backend/.env`

Copy the environment template and lock its permissions:

```bash
cd /opt/cinevault/backend
cp .env.ec2.example .env
chmod 600 .env
```

Generate strong random secrets for `SCHEDULER_SECRET` and (if enabling the Rust TUI provider) `TUI_PROVIDER_INTERNAL_TOKEN`:

```bash
echo "SCHEDULER_SECRET=$(openssl rand -hex 32)"
echo "TUI_PROVIDER_INTERNAL_TOKEN=$(openssl rand -hex 32)"
```

Edit `/opt/cinevault/backend/.env` (`nano .env`) and fill in your real values:

- **Required core values:**
  - `CINEVAULT_DOMAIN=api.yourdomain.com`
  - `CINEVAULT_TLS_EMAIL=you@yourdomain.com`
  - `FIREBASE_PROJECT_ID=<your-firebase-project-id>`
  - `FIRESTORE_DATABASE_ID=ai-studio-android-cinevaul-6c62e230-52e4-4a36-adad-a37e165a878c`
  - `FIREBASE_SA_HOST_PATH=/etc/cinevault/secrets/firebase-admin.json`
  - `GOOGLE_APPLICATION_CREDENTIALS=/run/secrets/firebase-admin.json`
  - `OWNER_EMAIL=jaiswaladitya880@gmail.com`
  - `SCHEDULER_SECRET=<64-char hex>`
  - `TMDB_READ_TOKEN=<your-tmdb-v4-token>` (or `TMDB_API_KEY`)
- **Keep production security enabled:**
  - `REQUIRE_PLAYBACK_AUTH=true`
  - `CORS_ALLOWED_ORIGINS=` (empty for native Android)

---

## 6. Deploying Playback Upstreams (Clear Separation)

### 6.1 Option A — Core CineVault Node Coordinator Only (Recommended First Boot)
Start **only** `caddy` + `cinevault-backend` first to confirm HTTPS, Firebase Admin connectivity, and `/health` before adding optional upstreams. Leave `MOVIEBOX_BASE_URL=` blank until Step 6.2 is cloned and running.

```bash
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml config --quiet
docker compose -f docker-compose.ec2.yml up -d --build
```

### 6.2 Option B — Add the Dedicated MovieBox FastAPI Upstream (`moviebox-api:8000`)
CineVault's Node coordinator does **not** bundle the third-party MovieBox server code. To run `solo12345689/moviebox-internal-api` on the private `cinevault_internal` network:

1. Clone the upstream repository separately on EC2:
   ```bash
   sudo mkdir -p /opt/moviebox-internal-api
   sudo chown -R "$USER:$USER" /opt/moviebox-internal-api
   git clone https://github.com/solo12345689/moviebox-internal-api.git /opt/moviebox-internal-api
   ```
2. Verify that `/opt/moviebox-internal-api/moviebox_api_server.py` exists (and inspect any upstream `requirements.txt` or runtime changes in that repo).
3. Update `/opt/cinevault/backend/.env`:
   ```env
   MOVIEBOX_REPO_PATH=/opt/moviebox-internal-api
   MOVIEBOX_BASE_URL=http://moviebox-api:8000
   ```
   *(Only set `MOVIEBOX_BASE_URL=http://moviebox-api:8000` once `moviebox-internal-api` is cloned and started via `--profile moviebox`.)*
4. Validate and start with `--profile moviebox`:
   ```bash
   cd /opt/cinevault/backend
   docker compose -f docker-compose.ec2.yml --profile moviebox config --quiet
   docker compose -f docker-compose.ec2.yml --profile moviebox up -d --build
   ```

### 6.3 Option C — Add the Optional Headless Rust TUI Provider (`cinevault-tui-provider:8090`)
The Rust provider is **disabled by default** and requires a non-empty `TUI_PROVIDER_INTERNAL_TOKEN`.

1. In `/opt/cinevault/backend/.env`:
   ```env
   TUI_PROVIDER_ENABLED=true
   TUI_PROVIDER_BASE_URL=http://cinevault-tui-provider:8090
   TUI_PROVIDER_INTERNAL_TOKEN=<64-char hex>
   # Configure one or more real upstream URLs you control/host:
   TUI_MOVIEBOX_UPSTREAM_URL=
   TUI_FOURKHDHUB_UPSTREAM_URL=
   TUI_DRAMACHI_UPSTREAM_URL=
   TUI_STREMIO_ADDON_URLS=
   ```
2. Validate and start with `--profile tui` (or combine `--profile moviebox --profile tui`):
   ```bash
   cd /opt/cinevault/backend
   docker compose -f docker-compose.ec2.yml --profile moviebox --profile tui config --quiet
   docker compose -f docker-compose.ec2.yml --profile moviebox --profile tui up -d --build
   ```

### 6.4 Other External Playback Providers
The following providers are **not** built or deployed by this Compose file and require separately hosted upstream services if you choose to use them:
- **`MXPLAYER_BASE_URL`** — separately deployed MX Player adapter/upstream returning non-DRM HLS/DASH streams.
- **`ANIFLOW_BASE_URL`** — separately deployed AniFlow anime HLS upstream.
- **`HIANIME_BASE_URL`** (with `HIANIME_ENABLED=true`) — separately deployed HiAnime fallback upstream.

Leave any undeployed provider's `*_BASE_URL` blank; CineVault's health monitor marks it unconfigured and never blocks other healthy providers.

---

## 7. Post-Deployment Verification Commands (Run on EC2)

### 7.1 Container & Network Verification
```bash
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml ps
# Confirm ONLY ports 80 and 443 are listening publicly (8080, 8090, 8000 must NOT appear)
sudo ss -tulpn | grep -E ':(80|443|8080|8090|8000)\b'
```

### 7.2 HTTPS, Firebase Admin & Provider Checks
Replace `api.yourdomain.com` with your `CINEVAULT_DOMAIN`:

```bash
# 1. Core health + Firebase Admin status (`firebaseReady: true`, `firebase.mode: "connected"`)
curl -fsS https://api.yourdomain.com/health | jq .

# 2. Playback health across all registered providers
curl -fsS https://api.yourdomain.com/api/playback/health | jq .

# 3. Verify registered providers include moviebox, mxplayer, aniflow, hianime, and tui
curl -fsS https://api.yourdomain.com/api/playback/providers | jq .

# 4. Verify unauthenticated source resolution is rejected with HTTP 401
curl -i "https://api.yourdomain.com/api/playback/sources/tmdb_movie_27205?title=Inception&mediaType=MOVIE"

# 5. Verify wildcard CORS is NOT returned for untrusted browser origins
curl -i -H "Origin: https://untrusted.example" https://api.yourdomain.com/health | grep -i access-control || echo "Confirmed: no wildcard CORS"
```

### 7.3 Run the Node.js Test Suite Inside the Deployed Container
```bash
docker exec cinevault-backend npm test
```

### 7.4 Android App Connection
1. Open the **CineVault** Android app and sign in with Google (required for `/api/playback/sources/*`).
2. Go to the **Server** tab and set **Cloud Playback API & Ingestion Worker URL** to:
   ```text
   https://api.yourdomain.com
   ```
3. Tap **Save & Test Connection** — verify **Backend Reachable**, Firebase Ready, and active upstream providers.
4. Open a title Detail screen, confirm Watch Now availability, and test actual **Media3** playback with a real upstream provider deployed.

---

## 8. Operations: Logs, Updates, Rollback & Backups

### Inspect Logs
```bash
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml logs -f --tail=100 cinevault-backend caddy
# If optional profiles are active:
docker compose -f docker-compose.ec2.yml --profile moviebox --profile tui logs -f --tail=100
```

### Zero-Downtime Update
```bash
cd /opt/cinevault
git fetch origin main
git checkout main
git pull --ff-only origin main
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml config --quiet
docker compose -f docker-compose.ec2.yml up -d --build
```
*(Add `--profile moviebox` and/or `--profile tui` if those profiles are enabled on your host.)*

### Rollback to Previous Commit
```bash
cd /opt/cinevault
git log --oneline -n 5
git checkout <PREVIOUS_COMMIT_SHA>
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml up -d --build
```

### Persistent Data & Backups
- **Firestore Catalogue & User Data:** Stored in Google Cloud / Firebase Firestore — configure scheduled Firestore exports in Google Cloud Console.
- **Caddy Certificates & Config:** Stored in Docker volumes `caddy_data` and `caddy_config`.
- **Host Secrets:** Keep an encrypted offline backup of `/etc/cinevault/secrets/firebase-admin.json` and `/opt/cinevault/backend/.env` — never commit either file to Git.

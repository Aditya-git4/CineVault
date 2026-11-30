# CineVault on AWS EC2 — Movies, Series & Anime with the AniWorld Provider

This is the end-to-end runbook for running CineVault on your EC2 box and getting
the Android app to show **movies, TV series and anime**, with real playable
streams coming from the new **AniWorld provider** (AniWorld + SerienStream).

Everything below assumes the repo is `Aditya-git4/CineVault` and the EC2 host is
the Ubuntu x86_64 instance the Compose file was written for
(`m7i-flex.large`, 8 GB RAM, 20 GB+ gp3).

---

## 0. How it fits together

```
Android app (CineVault)
   │  /api/catalogue/*        → TMDB (movies, series) + AniList (anime)
   │  /api/playback/*         → PlaybackEngine
   ▼
cinevault-backend  (Node, port 8080, private)
   ├── MovieBox / MX Player / AniFlow / HiAnime   (optional upstreams)
   ├── TUI provider                               (optional Rust)
   ├── AniWorld provider  ──►  cinevault-aniworld-provider (Python, port 8095, private)
   │                                │
   │                                └── aniworld package → aniworld.to / serienstream.to
   │                                                       → VOE / Vidoza / Vidmoly / Filemoon
   └── /api/playback/relay  ──►  same sidecar (VPN namespace) ──► stream CDN
```

Two independent halves:

| Half | Needs | Gives you |
|---|---|---|
| **Catalogue** | TMDB token (free) | Home rows, search, detail pages, posters |
| **Playback** | AniWorld sidecar (enabled) | Actual streams for anime/series |

Anime catalogue rows work with **no keys at all** (AniList). Movies/series rows
need a TMDB token.

---

## 1. Prepare the EC2 instance

Connect:

```bash
ssh -i ~/your-key.pem ubuntu@<EC2_PUBLIC_IP>
```

Install Docker + Compose v2 + git:

```bash
sudo apt-get update
sudo apt-get install -y git
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker "$USER"
newgrp docker          # or log out / back in
docker --version && docker compose version
```

> The AniWorld image downloads Chromium during build. Give the root volume at
> least **30 GB** (20 GB works but is tight after two images + Docker cache).

**Security group:** inbound `22` from your IP only. If you use the
`domain-tls` profile also allow `80` and `443`. With the `quick-tunnel` profile
you need **no** inbound ports at all — Cloudflare connects outbound.

---

## 2. Clone the repo and create `.env`

```bash
sudo mkdir -p /opt/cinevault
sudo chown "$USER":"$USER" /opt/cinevault
git clone https://github.com/Aditya-git4/CineVault.git /opt/cinevault
cd /opt/cinevault/backend
cp env.ec2.example .env
```

Generate the internal token the sidecar and the backend share:

```bash
openssl rand -hex 32
```

Edit `.env` (`nano .env`) and set these values:

```ini
NODE_ENV=production

# --- Catalogue: movies + TV series (free key from https://www.themoviedb.org/settings/api)
TMDB_READ_TOKEN=eyJhbGciOi...your-TMDB-v4-read-token

# --- AniWorld egress VPN (REQUIRED — see "Geo-blocking" below)
# Get this pair from https://account.proton.me -> Account -> OpenVPN / IKEv2 username.
# It is NOT your Proton account email/password.
PROTONVPN_OPENVPN_USER=<openvpn username>
PROTONVPN_OPENVPN_PASSWORD=<openvpn password>
ANIWORLD_VPN_SERVICE_PROVIDER=protonvpn
ANIWORLD_VPN_TYPE=openvpn
ANIWORLD_VPN_FREE_ONLY=on
ANIWORLD_VPN_SERVER_COUNTRIES=Netherlands

# --- AniWorld provider (this is what makes playback work)
ANIWORLD_PROVIDER_ENABLED=true
ANIWORLD_PROVIDER_BASE_URL=http://cinevault-aniworld-provider:8095
ANIWORLD_PROVIDER_INTERNAL_TOKEN=<paste the openssl rand -hex 32 output>
ANIWORLD_HOSTER_ORDER=Vidoza,Vidmoly,VOE,Filemoon,Doodstream
ANIWORLD_INCLUDE_MOVIES=false

# --- Auth (see step 3)
REQUIRE_PLAYBACK_AUTH=false
```

### Geo-blocking (read this before you wonder why playback fails)

`aniworld.to` and `serienstream.to` return **HTTP 403** to datacenter IPs —
including AWS `ap-south-1` (Mumbai) — even with browser impersonation. This is
server-side bot/geo protection, not a bug in CineVault.

The Compose stack therefore starts a **Gluetun** container
(`cinevault-aniworld-vpn`) and runs the AniWorld sidecar inside its network
namespace, so extraction requests leave through the VPN.

Verified from this exact setup: a **ProtonVPN free (Netherlands)** exit IP made
`aniworld.to` return **200**, search return real titles, and `/sources` return a
playable VOE HLS URL. ProtonVPN free has no data cap and needs no config file —
just the OpenVPN/IKEv2 credential pair above.

### Why there is a relay (and why video now uses the VPN)

Hoster tokens are **bound to the IP that extracted them**. The same VOE URL
returned **200** from the Dutch VPN and **403** from AWS Mumbai *and* from an
Indian residential IP. A phone therefore cannot play the raw URL directly.

`cinevault-backend` re-exposes AniWorld sources as **signed, expiring**
`/api/playback/relay` URLs (HMAC, default 6 h) and proxies the bytes through the
sidecar's VPN namespace:

```
phone → Cloudflare tunnel → backend → sidecar (VPN) → CDN
```

HLS manifests are rewritten recursively (variant playlists, AES keys, init maps,
segments), so the player never needs to reach a raw CDN URL. The signature is
the access control, which is why ExoPlayer can fetch segments without a
Firebase header; only URLs returned by a provider are ever wrapped, and the
sidecar independently rejects private/loopback targets.

Practical consequence: **video now traverses the VPN and your EC2 instance**
(ProtonVPN free has no data cap, but EC2 egress is ~$0.09/GB after the free
tier). Keep `PLAYBACK_RELAY_TTL_SECONDS` at 6 h unless you have a reason to
change it. If a proxy ever drops the `Host` header, set `PUBLIC_BASE_URL` to
your tunnel origin and the relay will use it.

Leave `MOVIEBOX_BASE_URL`, `MXPLAYER_BASE_URL`, `ANIFLOW_BASE_URL`,
`HIANIME_BASE_URL` and `TUI_PROVIDER_BASE_URL` **blank** unless you actually
deploy those upstreams. Blank = disabled, no latency, no errors.

> **MovieBox status (verified 2026-11):** the public upstream returns the same
> anti-piracy placeholder MP4 for every title, in every region, and its
> `/resource-position/v2` recovery endpoint returns an empty list for guest
> sessions. The CineVault adapter now detects and rejects that clip, so movies
> fail with `NO_STREAM_FOUND` instead of playing a 23-second notice. Leave
> `MOVIEBOX_BASE_URL` blank until a working upstream (or a VIP account) is
> available; anime/series via AniWorld are unaffected.

---

## 3. Firebase: pick one path

The Compose file bind-mounts a Firebase service-account file with
`create_host_path: false`, so the file must exist before the backend starts.

### Path A — personal setup, no Firebase (fastest)

Catalogue and AniWorld playback do **not** need Firebase. Only cloud watch
progress and personal-media sync do.

```bash
mkdir -p /opt/cinevault/backend/secrets
echo '{}' > /opt/cinevault/backend/secrets/firebase-admin.json
chmod 600 /opt/cinevault/backend/secrets/firebase-admin.json
```

With `REQUIRE_PLAYBACK_AUTH=false` the backend starts in `stateless` /
`misconfigured` Firebase mode and serves everything except progress sync.
Use **guest mode** in the app.

### Path B — full Firebase (progress sync, Google sign-in)

1. Firebase console → Project settings → Service accounts → *Generate new
   private key*.
2. Upload it to the host **outside Git**:

```bash
scp -i ~/your-key.pem firebase-admin.json ubuntu@<EC2_IP>:/opt/cinevault/backend/secrets/firebase-admin.json
chmod 600 /opt/cinevault/backend/secrets/firebase-admin.json
```

3. In `.env` set `FIREBASE_PROJECT_ID=your-project-id` and
   `REQUIRE_PLAYBACK_AUTH=true`.
4. The app must then sign in (Google or email) instead of guest mode.

Never commit that JSON. `.gitignore` and `.dockerignore` already exclude it.

---

## 4. Build and start

From `/opt/cinevault/backend`:

```bash
docker compose -f docker-compose.ec2.yml --profile quick-tunnel --profile aniworld up -d --build
```

This starts three AniWorld-related containers: the Gluetun VPN
(`cinevault-aniworld-vpn`), the sidecar (`cinevault-aniworld-provider`, sharing
the VPN's network namespace), and the backend. First build takes 5–10 minutes
(Chromium is the slow part). Watch it:

```bash
docker compose -f docker-compose.ec2.yml logs -f --tail=50
```

You want:

```
cinevault-aniworld-vpn       | ... VPN connection successful / Public IP address is ...
cinevault-backend            | [CineVault] listening on ...
cinevault-aniworld-provider  | Uvicorn running on http://0.0.0.0:8095
cinevault-cloudflared        | ... https://<random>.trycloudflare.com
```

Confirm the sidecar is really exiting through the VPN (should be a Dutch IP):

```bash
docker compose -f docker-compose.ec2.yml exec cinevault-aniworld-provider \
  curl -s https://ipinfo.io/json | grep -E '"ip"|"country"'
```

If the VPN container is stuck connecting, check its logs and verify the
OpenVPN credentials:

```bash
docker compose -f docker-compose.ec2.yml logs --tail=80 cinevault-aniworld-vpn
```

Get your HTTPS URL:

```bash
docker compose -f docker-compose.ec2.yml logs cloudflared | grep -o 'https://[a-z0-9-]*\.trycloudflare\.com' | tail -1
```

> Quick-tunnel URLs change every restart. For a stable URL use a named
> Cloudflare tunnel or the `domain-tls` profile with a real domain:
> `docker compose -f docker-compose.ec2.yml --profile domain-tls --profile aniworld up -d --build`
> with `CINEVAULT_DOMAIN` and `CINEVAULT_TLS_EMAIL` set in `.env`.

---

## 5. Verify before touching the phone

```bash
BASE=https://<your-tunnel>.trycloudflare.com

# 1. Backend alive + which providers are configured
curl -s $BASE/health | python3 -m json.tool

# 2. Provider health (aniworld should be healthy, others false)
curl -s $BASE/api/playback/health | python3 -m json.tool

# 3. Catalogue has content
curl -s "$BASE/api/catalogue/home" | head -c 400

# 4. Anime search works
curl -s "$BASE/api/catalogue/search?q=solo%20leveling&category=ANIME" | head -c 400
```

Expected in `/health`: `"ANIWORLD": true` inside `providers`, and
`metadataProviders.TMDB: true` if you set the token.

If you enabled `REQUIRE_PLAYBACK_AUTH=true`, step 2 still works but playback
calls need a Firebase ID token. For a first run, `false` is much easier.

Direct sidecar sanity check (inside the private network only):

```bash
docker compose -f docker-compose.ec2.yml exec cinevault-aniworld-provider \
  curl -s -H "X-Internal-Token: $ANIWORLD_PROVIDER_INTERNAL_TOKEN" \
  http://127.0.0.1:8095/api/aniworld/health
```

---

## 6. Point the Android app at the server

Build/install the app (`./gradlew assembleDebug`, or the existing
`.github/workflows/android-release.yml`), open **Server settings**, and fill in:

| Field | Value |
|---|---|
| Primary Cloud Playback API URL (AWS EC2 / Tunnel) | `https://<your-tunnel>.trycloudflare.com` |
| Optional Secondary Backend URL | leave blank (or a second host for failover) |
| Optional Auth / Bearer Token | blank when using Google sign-in / guest mode |
| Optional Direct MovieBox FastAPI URL (Legacy) | **blank** |

Then **Test Connection**. Home should show Trending Movies, Trending TV Series,
Trending Anime and Seasonal Anime rows.

To play an episode: open a title → pick season/episode → the backend resolves
through AniWorld first, then any other enabled provider.

### Notes about anime episode numbers

AniList/TMDB numbering and AniWorld numbering don't always agree (cour vs.
season). If an episode 404s, the sidecar returns `NO_STREAM_FOUND` and the app
shows the other providers' statuses rather than a fake stream. Prefer titles
where season 1 episode 1 exists on AniWorld; the provider probes that pair for
the availability badge.

---

## 7. Day-2 operations

```bash
cd /opt/cinevault/backend

# status
docker compose -f docker-compose.ec2.yml ps

# logs
docker compose -f docker-compose.ec2.yml logs -f --tail=100 cinevault-backend
docker compose -f docker-compose.ec2.yml logs -f --tail=100 cinevault-aniworld-provider

# restart just the sidecar (after changing ANIWORLD_* in .env)
docker compose -f docker-compose.ec2.yml --profile aniworld up -d cinevault-aniworld-provider

# update code
git pull
docker compose -f docker-compose.ec2.yml --profile quick-tunnel --profile aniworld up -d --build

# reclaim space
docker image prune -f
docker builder prune -f
```

Disk/memory budgets on the target instance:

| Service | RAM limit |
|---|---|
| backend | 1 GB |
| aniworld sidecar | 1.5 GB |
| cloudflared | 128 MB |
| caddy (only if domain-tls) | 256 MB |

Keep `ANIWORLD_SOURCE_CACHE_SECONDS` at 60–120. Stream URLs expire, so caching
them longer produces dead links.

---

## 8. Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `aniworld` provider `enabled:false` | token missing/short or flag false | `ANIWORLD_PROVIDER_ENABLED=true` + ≥16-char token, then recreate container |
| provider `healthy:false`, message "rejected the internal token" | `.env` token ≠ sidecar env | same value in both; `up -d --force-recreate` |
| `status: unhealthy`, `aniworld package unavailable` | pip/browser install failed during build | `docker compose build --no-cache cinevault-aniworld-provider` |
| Availability always `NO_PROVIDER_MATCH` | title not on AniWorld/SerienStream | normal; provider is anime/series only |
| `NO_STREAM_FOUND` with `attempts` all failed | hoster down or CAPTCHA | reorder `ANIWORLD_HOSTER_ORDER`, retry; check sidecar logs |
| Search/extraction returns **403** | site blocks the egress IP | confirm `cinevault-aniworld-vpn` is healthy and the sidecar shows a Dutch exit IP (see step 4). Datacenter IPs without the VPN are always blocked. |
| VPN container `unhealthy` / stuck connecting | wrong OpenVPN credentials or provider blocked | verify `PROTONVPN_OPENVPN_USER/PASSWORD` (OpenVPN pair, not account login); try another `ANIWORLD_VPN_SERVER_COUNTRIES` |
| 403 when the player opens the stream | CDN wants a referer | the adapter already sends `Referer`; if it persists, try a different hoster order |
| Player gets **403** on `/api/playback/relay?...` | signature expired or truncated | the URL is time-limited (`PLAYBACK_RELAY_TTL_SECONDS`); re-resolve sources. Do not hand-edit the query string. |
| Player gets **502** on `/api/playback/relay?...` | sidecar could not fetch the CDN URL | check `docker logs cinevault-aniworld-provider`; confirm the VPN is healthy and the extracted URL is still fresh |
| Relay URLs point at `cinevault-backend:8080` | proxy dropped `Host` | set `PUBLIC_BASE_URL=https://<your-tunnel-or-domain>` in `.env` and recreate the backend |
| Playback returns `AUTHENTICATION_REQUIRED` | `REQUIRE_PLAYBACK_AUTH=true` without a Firebase token | sign in in the app, or set it to `false` for personal use |
| Movies/series rows empty | TMDB token missing/invalid | set `TMDB_READ_TOKEN`, restart backend |
| Compose refuses to start backend | missing Firebase bind-mount file | do step 3 Path A |
| Container OOM-killed | Chromium + backend on a small instance | keep `mem_limit`s, or use a 4 GB+ instance |

Useful log greps:

```bash
docker compose -f docker-compose.ec2.yml logs cinevault-backend | grep -i aniworld
docker compose -f docker-compose.ec2.yml logs cinevault-aniworld-provider | grep -iE 'hoster|error|traceback'
```

---

## 9. Security and legal notes

- Both provider ports (`8095`, `8090`) are `expose`, never `ports` — nothing on
  the sidecar is reachable from the internet, only from `cinevault-backend`.
- The internal token is the only credential between backend and sidecar. Rotate
  it by changing `.env` and recreating both containers.
- `PROTONVPN_OPENVPN_USER/PASSWORD` live only in `.env` (mode `600`) and are
  read by the Gluetun container. They are the revocable OpenVPN/IKEv2 pair, not
  your Proton account login. Rotate them at `account.proton.me` if leaked.
- The sidecar shares the VPN's network namespace, so its port `8095` is served
  by `cinevault-aniworld-vpn` and remains internal-only. Nothing is published.
- `/health` and `/api/playback/providers` are public on your tunnel. If the URL
  leaks, anyone can see provider names. Set `CORS_ALLOWED_ORIGINS` if you add a
  web client, and consider a named tunnel with Cloudflare Access.
- AniWorld/SerienStream host third-party content and are geo-restricted. The
  provider is **disabled by default** and is a user-configured integration; you
  are responsible for complying with the laws and terms that apply to you. Do
  not enable it for public multi-user traffic.
- Never commit `.env`, `secrets/firebase-admin.json`, or AWS keys. Both are
  already gitignored; keep them that way.

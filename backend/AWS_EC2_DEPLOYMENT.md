# CineVault — AWS EC2 (Ubuntu 24.04 LTS) Production Deployment Guide

This guide deploys CineVault's **Node.js Cloud Playback API** (`port 8080`, internal only), optional **Headless Rust MovieBox-TUI Provider** (`port 8090`, internal only), and **Caddy HTTPS Reverse Proxy** (`ports 80/443`) on an Amazon EC2 Ubuntu 24.04 LTS VPS while keeping **Firebase Firestore & Auth** as the independent cloud catalogue and personal-library database.

> **Important AWS Free Plan Notice:**  
> AWS Free Plan / Free Tier eligibility varies by account creation date and region. **Do NOT assume unlimited resources.** Before launching, verify inside the AWS Console Billing & EC2 Launch Wizard that:
> 1. Your selected instance type (**provisional:** `t3.small`, AMD64 — or `t3.micro` if `t3.small` is not Free-Plan-eligible on your account) shows **"Free tier eligible"** or fits within your AWS Free Plan credit balance.
> 2. Your EBS volume (**provisional:** `20 GB gp3`) fits within your Free Plan storage allowance and cost budget.
> 3. You configure an **AWS Budgets alert** (e.g., $1 USD threshold) immediately after launching.
> 4. **Never commit** AWS credentials, `.pem` SSH keys, Firebase Admin JSON keys, or `.env` files to git.

---

## 1. Architecture & Port Map

```text
Android CineVault App (Media3)
   ├── Firebase Firestore / Auth (Independent Cloud Catalogue & Personal Library)
   ├── Direct CDN Video Playback (HLS / DASH / MP4 — NO transcoding on EC2)
   └── HTTPS (443) ──▶ EC2 Caddy Reverse Proxy (ports 80/443 ONLY)
                          └── Internal Docker Network (`cinevault_internal`)
                                ├── cinevault-backend (Node.js :8080 — NOT publicly exposed)
                                │     ├──▶ MovieBox upstream (optional, MOVIEBOX_BASE_URL)
                                │     ├──▶ MX Player upstream (optional, MXPLAYER_BASE_URL)
                                │     ├──▶ AniFlow upstream (optional, ANIFLOW_BASE_URL)
                                │     ├──▶ HiAnime upstream (optional, HIANIME_ENABLED=true)
                                │     └──▶ cinevault-tui-provider (Rust :8090, optional `--profile tui`,
                                │           authenticated via X-Internal-Token — NOT publicly exposed)
                                └── Persistent Volumes (caddy_data, caddy_config, cinevault_logs)
```

---

## 2. Provision Amazon EC2 Instance (Manual AWS Console Steps)

1. Open **AWS EC2 Console** → select region **`ap-south-1` (Asia Pacific — Mumbai)**.
2. Click **Launch Instance**:
   - **Name:** `cinevault-backend`
   - **AMI:** `Ubuntu Server 24.04 LTS (HVM), SSD Volume Type` — **64-bit (x86 / AMD64)**
   - **Instance Type:** `t3.small` *(verify Free Plan eligibility/credits in the console; fall back to `t3.micro` if required)*
   - **Key Pair:** Create or select an ED25519 `.pem` key pair (keep locally with `chmod 400`, never upload to git).
   - **Storage:** `20 GB gp3` *(verify Free Plan storage eligibility/cost before confirming)*.
   - **Security Group (Inbound Rules):**
     - `SSH (TCP 22)` — **My IP only** (never `0.0.0.0/0` in production)
     - `HTTP (TCP 80)` — `0.0.0.0/0` and `::/0` (required for Let's Encrypt ACME challenge & HTTP→HTTPS redirect)
     - `HTTPS (TCP 443)` — `0.0.0.0/0` and `::/0`
     - **DO NOT open ports `8080`, `8090`, or `8000` in the Security Group.**
3. Allocate an **Elastic IP** (or note your public IPv4 — note AWS charges for unattached Elastic IPs and public IPv4 hours beyond free-tier allowances; check AWS Free Plan terms) and point a DNS **`A` record** for `api.yourdomain.com` to the instance's public IPv4 address.

---

## 3. Server Bootstrap, Swap & Host Firewall (`ufw`)

Connect via SSH from your local computer:

```bash
ssh -i /path/to/your-key.pem ubuntu@<EC2_PUBLIC_IP>
```

Update Ubuntu 24.04 LTS, configure a 2 GB swap file (prevents OOM during Rust Docker compilation on `t3.small`), and lock down `ufw`:

```bash
sudo apt-get update && sudo apt-get upgrade -y
sudo apt-get install -y ca-certificates curl gnupg git ufw jq

# Add 2 GB swapfile (safe for Rust release builds on 2 GB RAM instances)
sudo fallocate -l 2G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# Configure host firewall (ONLY SSH, HTTP, HTTPS allowed)
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw allow 22/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw --force enable
sudo ufw status verbose
```

---

## 4. Install Docker Engine & Docker Compose Plugin (Official Docker Repo)

```bash
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc

echo \
  "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu \
  $(. /etc/os-release && echo "$VERSION_CODENAME") stable" | \
  sudo tee /etc/apt/sources.list.d/docker.list > /dev/null

sudo apt-get update
sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin

sudo usermod -aG docker "$USER"
newgrp docker

docker --version
docker compose version
```

---

## 5. Deploy CineVault Backend & Environment Configuration

Clone or upload your CineVault repository to `/opt/cinevault`:

```bash
sudo mkdir -p /opt/cinevault
sudo chown -R "$USER":"$USER" /opt/cinevault
git clone <YOUR_CINEVAULT_REPO_URL> /opt/cinevault
cd /opt/cinevault/backend
```

Create your production `.env` file from the template and lock permissions:

```bash
cp .env.ec2.example .env
chmod 600 .env
```

Generate strong random internal secrets (for `SCHEDULER_SECRET` and optional `TUI_PROVIDER_INTERNAL_TOKEN`):

```bash
openssl rand -hex 32
openssl rand -hex 32
```

Edit `/opt/cinevault/backend/.env`:

```bash
nano /opt/cinevault/backend/.env
```

Set at minimum:
- `CINEVAULT_DOMAIN=api.yourdomain.com`
- `CINEVAULT_TLS_EMAIL=you@yourdomain.com`
- `MOVIEBOX_BASE_URL=...` (and/or `MXPLAYER_BASE_URL`, `ANIFLOW_BASE_URL`)
- To enable the optional headless Rust provider:
  - `TUI_PROVIDER_ENABLED=true`
  - `TUI_PROVIDER_BASE_URL=http://cinevault-tui-provider:8090`
  - `TUI_PROVIDER_INTERNAL_TOKEN=<generated_64_hex_secret>`
  - One or more of `TUI_MOVIEBOX_UPSTREAM_URL`, `TUI_FOURKHDHUB_UPSTREAM_URL`, `TUI_DRAMACHI_UPSTREAM_URL`, `TUI_STREMIO_ADDON_URLS`

---

## 6. Start Containers & Verify HTTPS

### Option A — Standard Deployment (Node.js Backend + Caddy HTTPS Only; Rust Provider Disabled)

```bash
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml up -d --build
```

### Option B — With Optional Headless Rust MovieBox-TUI Provider Enabled

```bash
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml --profile tui up -d --build
```

Check running containers and confirm NO internal application ports (`8080`, `8090`) are published publicly:

```bash
docker compose -f docker-compose.ec2.yml ps
sudo ss -tulpn | grep -E ':(80|443|8080|8090)\b'
```

Expected: ONLY ports `80` and `443` (owned by Docker/Caddy) appear on `0.0.0.0` / `::`. Ports `8080` and `8090` must NOT be listening on public interfaces.

---

## 7. Health-Check Verification Commands

Run on the EC2 server (or from your laptop for public HTTPS checks):

```bash
# 1. Verify public HTTPS reverse proxy -> Node.js backend
curl -fsS https://api.yourdomain.com/health | jq .
curl -fsS https://api.yourdomain.com/api/playback/health | jq .
curl -fsS https://api.yourdomain.com/api/playback/providers | jq .

# 2. Confirm internal Rust prefix is blocked publicly (must return 404)
curl -i https://api.yourdomain.com/api/tui/health

# 3. If `--profile tui` is running, verify internal Rust API from inside the Docker network
source /opt/cinevault/backend/.env
docker compose -f docker-compose.ec2.yml exec cinevault-backend \
  node -e "fetch('http://cinevault-tui-provider:8090/api/tui/health', {headers:{'X-Internal-Token': process.env.TUI_PROVIDER_INTERNAL_TOKEN || ''}}).then(r=>r.text()).then(console.log)"
```

---

## 8. Configure CineVault Android App

1. Open CineVault on Android → **Server** tab.
2. Enter your **Primary Cloud Playback API URL (AWS EC2)**:
   ```text
   https://api.yourdomain.com
   ```
   *(No trailing slash, no `/api/playback/health` suffix, no `localhost`.)*
3. *(Optional)* Enter a **Secondary Backend URL (Failover)** (e.g. a Cloud Run or second VPS HTTPS endpoint). If AWS EC2 is unreachable, CineVault automatically fails over to the secondary backend while keeping Firebase catalogue & personal library working independently.
4. Tap **Test Connection** → verify individual provider statuses (MovieBox, MX Player, AniFlow, HiAnime, MovieBox-TUI Rust) → tap **Save Server Settings**.
5. Force-close and reopen CineVault to confirm the URL persists and auto-checks health.
6. Use the **Test Media3 Player** diagnostic button on the Server tab to verify native Media3 HLS playback on your device.

---

## 9. Updates & Rollback

### Safe Update Procedure
```bash
cd /opt/cinevault
git fetch origin
git log -n 3 --oneline
# Record current commit hash for rollback:
git rev-parse HEAD > /opt/cinevault/.last_known_good_commit

git pull --ff-only origin main
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml up -d --build
# (add `--profile tui` if using the optional Rust provider)

curl -fsS https://api.yourdomain.com/api/playback/health | jq .status
```

### Fast Rollback Procedure
```bash
cd /opt/cinevault
PREV=$(cat /opt/cinevault/.last_known_good_commit)
git checkout "$PREV"
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml up -d --build
curl -fsS https://api.yourdomain.com/health | jq .
```

---

## 10. Logs & Backups

### Viewing Persistent Logs
```bash
cd /opt/cinevault/backend
docker compose -f docker-compose.ec2.yml logs -f --tail=100 cinevault-backend
docker compose -f docker-compose.ec2.yml logs -f --tail=100 caddy
# Optional Rust service logs:
docker compose -f docker-compose.ec2.yml --profile tui logs -f --tail=100 cinevault-tui-provider
```

### Backup Strategy
- **Catalogue, Watchlist, Favourites, Ratings, History:** Stored independently in **Firebase Firestore** (survives complete EC2 loss). Periodically export Firestore collections via Firebase/GCP CLI if desired.
- **EC2 Configuration & Caddy TLS Certificates:** Back up `/opt/cinevault/backend/.env` (encrypted off-box, e.g. password manager) and optionally snapshot the `caddy_data` volume:

```bash
mkdir -p ~/cinevault-backups
docker run --rm \
  -v backend_caddy_data:/data:ro \
  -v ~/cinevault-backups:/backup \
  alpine tar czf "/backup/caddy_data_$(date +%Y%m%d).tar.gz" -C /data .
```

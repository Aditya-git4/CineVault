# CineVault Torrent Bridge

Internal-only fallback used when an AnimeTosho release has **no working DDL
mirror**. It turns a magnet URI into a seekable HTTP video stream that
`PlaybackEngine` can hand to ExoPlayer.

```
phone -> backend relay -> torrent bridge -> BitTorrent swarm (via VPN)
```

## Endpoints

All endpoints except `/` require `X-Internal-Token` matching
`TORRENT_BRIDGE_INTERNAL_TOKEN` (minimum 16 characters).

- `GET /` — readiness probe (used by Docker healthcheck).
- `GET /api/torrent/health` — active torrents, up/down speed.
- `GET /api/torrent/stream?magnet=<base64url>&season=1&episode=5` — streams the
  video file for the requested episode (or the largest file when no episode is
  given). Supports `Range` / `HEAD` (HTTP 206).

`magnet` accepts either a raw `magnet:?xt=...` URI or its base64url encoding.
The backend always sends the encoded form so the query string stays clean.

For batch torrents the bridge indexes file names (`S01E05`, `E05`, `- 05`,
`[05]`, …) and selects the matching episode. If several files exist and none
match, it returns 404 instead of silently playing the wrong episode.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `TORRENT_BRIDGE_INTERNAL_TOKEN` | *(required)* | Shared secret, >= 16 chars |
| `TORRENT_BRIDGE_PORT` | `8098` | Listen port |
| `TORRENT_IDLE_TTL_SECONDS` | `600` | Destroy idle torrents after this |
| `TORRENT_MAX_ACTIVE` | `8` | Max concurrent torrents (LRU eviction); keep >= probe concurrency |
| `TORRENT_MAX_READERS_PER_TORRENT` | `4` | Concurrent HTTP readers per torrent |
| `TORRENT_STREAM_IDLE_TIMEOUT_MS` | `25000` | Abort a stream that stops delivering bytes |
| `TORRENT_CACHE_MAX_BYTES` | `6442450944` | Evict idle sessions above this disk usage (`0` disables) |
| `TORRENT_CACHE_SWEEP_INTERVAL_MS` | `60000` | How often the disk cache is checked |
| `TORRENT_METADATA_TIMEOUT_MS` | `60000` | Wait for magnet metadata |

The piece store (`/data`) **must be a disk-backed volume**. A tmpfs there is
charged to the container's memory cgroup: a 2 GB movie would OOM-kill the
bridge partway through playback. The compose stack mounts
`torrent_bridge_data:/data` for this reason.

## Deployment

```bash
docker compose -f docker-compose.ec2.yml --profile animetosho up -d --build
```

Backend configuration:

```env
TORRENT_BRIDGE_BASE_URL=http://cinevault-torrent-bridge:8098
TORRENT_BRIDGE_INTERNAL_TOKEN=<same secret>
```

The bridge shares the AniWorld VPN network namespace; peer traffic never leaks
the host IP.

## Limitations

- Torrent playback is best-effort: it depends on swarm health and seeders.
- Startup latency is higher than DDL (metadata + first pieces).
- Batch torrents are supported by matching file names to the requested episode;
  when no file matches, the bridge returns 404 rather than guessing.

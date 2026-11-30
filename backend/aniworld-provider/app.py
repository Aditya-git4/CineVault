"""CineVault AniWorld provider sidecar.

Bridges the MIT-licensed `aniworld` package (AniWorld-Downloader) into
CineVault's playback provider contract, so AniWorld / SerienStream titles can be
resolved as ordinary playable streams by `PlaybackEngine`.

Design notes
------------
* Internal-only service. Every endpoint requires `X-Internal-Token` to match
  `ANIWORLD_PROVIDER_INTERNAL_TOKEN` (>= 16 chars). The container publishes no
  host port; only `cinevault-backend` reaches it on the private network.
* Fault isolation: a missing/broken `aniworld` install reports itself through
  `/api/aniworld/health` and returns 503 instead of crashing the process.
* No fabricated streams: every URL returned here comes from a real hoster
  extraction attempt. Failures are reported, never guessed.
* FastAPI runs these synchronous handlers in a worker thread, which is what we
  want because `aniworld` uses blocking HTTP and sometimes Playwright.
"""

from __future__ import annotations

import os
import re
import secrets
import threading
import time
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query

# --------------------------------------------------------------------------- #
# Configuration
# --------------------------------------------------------------------------- #

TOKEN = os.environ.get("ANIWORLD_PROVIDER_INTERNAL_TOKEN", "").strip()
MIN_TOKEN_LEN = 16
DEV_NO_AUTH = os.environ.get("ANIWORLD_PROVIDER_DEV_NO_AUTH", "").lower() in {"1", "true", "yes"}

# Hoster preference. Vidoza/Vidmoly rarely need a CAPTCHA, VOE sometimes does.
HOSTER_ORDER = [
    hoster.strip()
    for hoster in os.environ.get(
        "ANIWORLD_HOSTER_ORDER", "Vidoza,Vidmoly,VOE,Filemoon,Doodstream"
    ).split(",")
    if hoster.strip()
]
INCLUDE_MOVIES = os.environ.get("ANIWORLD_INCLUDE_MOVIES", "").lower() in {"1", "true", "yes"}
SEARCH_TTL_SECONDS = int(os.environ.get("ANIWORLD_SEARCH_CACHE_SECONDS", "120"))
SOURCE_TTL_SECONDS = int(os.environ.get("ANIWORLD_SOURCE_CACHE_SECONDS", "60"))
MAX_SEARCH_RESULTS = int(os.environ.get("ANIWORLD_MAX_SEARCH_RESULTS", "15"))

LANG_LABELS = ("German Dub", "English Sub", "German Sub", "English Dub")

SITE_BASE = {
    # AniWorld series:  https://aniworld.to/anime/stream/<slug>
    # SerienStream:     https://serienstream.to/serie/<slug>   (no "/stream/" segment)
    "aniworld": "https://aniworld.to/anime/stream/",
    "sto": "https://serienstream.to/serie/",
}

# --------------------------------------------------------------------------- #
# Optional dependency: `aniworld`
# --------------------------------------------------------------------------- #

IMPORT_ERROR: str | None = None
AniworldSeries = AniworldSeason = AniworldEpisode = None  # type: ignore[assignment]
SerienstreamSeries = SerienstreamSeason = SerienstreamEpisode = None  # type: ignore[assignment]
site_search = None  # type: ignore[assignment]

try:  # pragma: no cover - import shape depends on the installed package
    from aniworld.models.aniworld_to import (
        AniworldEpisode,
        AniworldSeason,
        AniworldSeries,
    )
    from aniworld.models.s_to import (
        SerienstreamEpisode,
        SerienstreamSeason,
        SerienstreamSeries,
    )
    from aniworld.web.sitesearch import search as site_search
except Exception as exc:  # noqa: BLE001 - report, never crash
    IMPORT_ERROR = f"{type(exc).__name__}: {exc}"

SERIES_CLASS = {"aniworld": AniworldSeries, "sto": SerienstreamSeries}
EPISODE_CLASS = {"aniworld": AniworldEpisode, "sto": SerienstreamEpisode}

# --------------------------------------------------------------------------- #
# Tiny TTL cache (search hits, series metadata, resolved streams)
# --------------------------------------------------------------------------- #

_cache: dict[str, tuple[float, Any]] = {}
_cache_lock = threading.Lock()


def cached(key: str, ttl_seconds: int, loader):
    if ttl_seconds <= 0:
        return loader()
    now = time.time()
    with _cache_lock:
        hit = _cache.get(key)
        if hit and hit[0] > now:
            return hit[1]
    value = loader()
    with _cache_lock:
        _cache[key] = (now + ttl_seconds, value)
        if len(_cache) > 512:
            for stale_key, (expires_at, _) in list(_cache.items()):
                if expires_at <= now:
                    _cache.pop(stale_key, None)
    return value


# --------------------------------------------------------------------------- #
# Helpers
# --------------------------------------------------------------------------- #


def ensure_ready() -> None:
    if IMPORT_ERROR:
        raise HTTPException(503, f"aniworld package unavailable: {IMPORT_ERROR}")


def require_token(
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> None:
    if DEV_NO_AUTH:
        return
    if len(TOKEN) < MIN_TOKEN_LEN:
        raise HTTPException(
            503,
            f"ANIWORLD_PROVIDER_INTERNAL_TOKEN must be set and at least {MIN_TOKEN_LEN} characters",
        )
    if not x_internal_token or not secrets.compare_digest(x_internal_token, TOKEN):
        raise HTTPException(401, "invalid internal token")


_ID_PATTERN = re.compile(r"^(aniworld|sto)_([a-z0-9\-]{1,120})$", re.IGNORECASE)
_SLUG_PATTERN = re.compile(r"/(?:anime|serie)/(?:stream/)?([a-z0-9\-]+)/?$", re.IGNORECASE)


def encode_id(url: str) -> str | None:
    """`https://aniworld.to/anime/stream/goblin-slayer` -> `aniworld_goblin-slayer`."""
    site = "aniworld" if "aniworld.to" in url else "sto" if "serienstream" in url or "s.to" in url else None
    if not site:
        return None
    match = _SLUG_PATTERN.search(url)
    if not match:
        return None
    return f"{site}_{match.group(1).lower()}"


def decode_id(external_id: str) -> tuple[str, str] | None:
    match = _ID_PATTERN.match(external_id or "")
    if not match:
        return None
    return match.group(1).lower(), match.group(2).lower()


def series_url(site: str, slug: str) -> str:
    return f"{SITE_BASE[site]}{slug}"


def episode_url(site: str, slug: str, season: int, episode: int) -> str:
    return f"{series_url(site, slug)}/staffel-{max(1, int(season))}/episode-{max(1, int(episode))}"


def resolve_language(language: str, audio: str) -> str:
    if language in LANG_LABELS:
        return language
    if (audio or "").strip().lower() == "dub":
        return "German Dub"
    return "English Sub"


def sites_for(media_type: str) -> tuple[str, ...]:
    kind = (media_type or "ANIME").upper()
    if kind == "SERIES":
        return ("sto", "aniworld")
    if kind == "MOVIE":
        return ("aniworld", "sto") if INCLUDE_MOVIES else ()
    return ("aniworld", "sto")


def intro_skip_from(episode) -> dict[str, float] | None:
    try:
        skip_times = episode.skip_times
    except Exception:  # noqa: BLE001 - AniSkip is best-effort metadata
        return None
    if not isinstance(skip_times, dict) or not skip_times.get("found"):
        return None
    for entry in skip_times.get("results") or []:
        if str(entry.get("skip_type")) != "op":
            continue
        interval = entry.get("interval") or {}
        start = float(interval.get("start_time") or 0)
        end = float(interval.get("end_time") or 0)
        if end > start > 0:
            return {"startSec": start, "endSec": end}
    return None


def available_languages(episode) -> list[str]:
    """Map AniWorld's (Audio, Subtitles) keys back to display labels."""
    labels: list[str] = []
    try:
        from aniworld.config import INVERSE_LANG_KEY_MAP, LANG_LABELS as SITE_LANG_LABELS

        for key in (episode.provider_data or {}):
            lang_key = INVERSE_LANG_KEY_MAP.get(key)
            label = SITE_LANG_LABELS.get(lang_key) if lang_key else None
            if label and label not in labels:
                labels.append(label)
    except Exception:  # noqa: BLE001
        pass
    return labels


# --------------------------------------------------------------------------- #
# Application
# --------------------------------------------------------------------------- #

app = FastAPI(title="CineVault AniWorld Provider", version="1.0.0")


@app.get("/")
def root() -> dict[str, Any]:
    return {
        "service": "cinevault-aniworld-provider",
        "ready": IMPORT_ERROR is None,
        "sites": list(SITE_BASE),
        "docs": "/docs",
    }


@app.get("/api/aniworld/health")
def health(_: None = Depends(require_token)) -> dict[str, Any]:
    if IMPORT_ERROR:
        return {
            "status": "unhealthy",
            "ready": False,
            "sites": [],
            "error": IMPORT_ERROR,
            "message": "aniworld package failed to import",
        }
    return {
        "status": "healthy",
        "ready": True,
        "sites": list(SITE_BASE),
        "hosters": HOSTER_ORDER,
        "moviesEnabled": INCLUDE_MOVIES,
        "providers": [{"id": "aniworld", "healthy": True}, {"id": "sto", "healthy": True}],
    }


@app.get("/api/aniworld/search")
def search(
    q: str = Query(..., min_length=1, max_length=200),
    mediaType: str = Query("ANIME"),
    limit: int = Query(MAX_SEARCH_RESULTS, ge=1, le=40),
    _: None = Depends(require_token),
) -> dict[str, Any]:
    ensure_ready()
    kind = (mediaType or "ANIME").upper()
    cache_key = f"search:{kind}:{q.lower()}:{limit}"

    def load() -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        seen: set[str] = set()
        for site in sites_for(kind):
            try:
                hits = site_search(site, q) or []
            except Exception:  # noqa: BLE001 - one site failing must not break the others
                continue
            for hit in hits:
                external_id = encode_id(str(hit.get("url") or ""))
                if not external_id or external_id in seen:
                    continue
                seen.add(external_id)
                items.append(
                    {
                        "externalId": external_id,
                        "title": str(hit.get("title") or q).replace("<em>", "").replace("</em>", "").strip(),
                        "posterUrl": str(hit.get("poster") or ""),
                        "site": site,
                        "mediaType": "ANIME" if kind == "ANIME" else kind,
                    }
                )
        return items

    return {"items": cached(cache_key, SEARCH_TTL_SECONDS, load)[:limit]}


@app.get("/api/aniworld/episodes")
def episodes(
    id: str = Query(..., min_length=3),
    _: None = Depends(require_token),
) -> dict[str, Any]:
    ensure_ready()
    decoded = decode_id(id)
    if not decoded:
        raise HTTPException(400, "id must look like 'aniworld_<slug>' or 'sto_<slug>'")
    site, slug = decoded
    series_cls = SERIES_CLASS.get(site)
    if series_cls is None:
        raise HTTPException(400, f"unsupported site '{site}'")

    def load() -> list[dict[str, Any]]:
        series = series_cls(series_url(site, slug))
        seasons: list[dict[str, Any]] = []
        for season in series.seasons or []:
            if getattr(season, "are_movies", False):
                continue
            entries = []
            for episode in season.episodes or []:
                entries.append(
                    {
                        "seasonNumber": int(season.season_number or 0),
                        "episodeNumber": int(episode.episode_number or 0),
                        "title": str(episode.title_en or episode.title_de or "").strip(),
                        "episodeId": episode.url,
                    }
                )
            if entries:
                seasons.append(
                    {
                        "seasonNumber": int(season.season_number or 0),
                        "label": f"Season {season.season_number}",
                        "episodes": entries,
                    }
                )
        return seasons

    return {"id": id, "site": site, "seasons": cached(f"episodes:{id}", SEARCH_TTL_SECONDS, load)}


@app.get("/api/aniworld/sources")
def sources(
    id: str = Query(""),
    episodeUrl: str = Query(""),
    season: int = Query(1, ge=0, le=200),
    episode: int = Query(1, ge=0, le=5000),
    language: str = Query(""),
    audio: str = Query(""),
    _: None = Depends(require_token),
) -> dict[str, Any]:
    ensure_ready()

    target_url = episodeUrl.strip()
    site = ""
    slug = ""
    if target_url:
        site = "aniworld" if "aniworld.to" in target_url else "sto"
        slug_match = _SLUG_PATTERN.search(target_url)
        slug = slug_match.group(1) if slug_match else ""
    else:
        decoded = decode_id(id)
        if not decoded:
            raise HTTPException(400, "id or episodeUrl is required")
        site, slug = decoded
        target_url = episode_url(site, slug, season, episode)

    episode_cls = EPISODE_CLASS.get(site)
    if episode_cls is None:
        raise HTTPException(400, f"unsupported site '{site}'")

    lang = resolve_language(language, audio)
    cache_key = f"sources:{target_url}:{lang}"

    def load() -> dict[str, Any]:
        instance = episode_cls(target_url)
        instance.selected_language = lang

        providers = list(instance.available_providers(lang) or ())
        if not providers:
            return {
                "status": "NO_STREAM_FOUND",
                "sources": [],
                "subtitles": [],
                "language": lang,
                "availableLanguages": available_languages(instance),
                "message": f"No hoster offers '{lang}' for this episode.",
            }

        ordered = [h for h in HOSTER_ORDER if h in providers]
        ordered += [h for h in providers if h not in ordered]

        attempts: list[dict[str, Any]] = []
        for hoster in ordered:
            try:
                instance.selected_provider = hoster  # resets cached redirect/provider URL
                stream = instance.stream_url
            except Exception as exc:  # noqa: BLE001 - try the next hoster
                attempts.append({"provider": hoster, "status": "FAILED", "message": str(exc)[:240]})
                continue
            if not stream:
                attempts.append({"provider": hoster, "status": "NO_STREAM_FOUND"})
                continue

            intro = intro_skip_from(instance)
            origin = SITE_BASE[site].split("/anime/")[0].split("/serie/")[0]
            return {
                "status": "AVAILABLE",
                "sources": [
                    {
                        "uri": stream,
                        "quality": "Auto",
                        "audioLanguage": lang,
                        "provider": "AniWorld",
                        "sourceProviderId": f"aniworld:{site}:{hoster.lower()}",
                        "headers": {"Referer": origin + "/", "User-Agent": "Mozilla/5.0"},
                        "introSkip": intro,
                    }
                ],
                "subtitles": [],
                "language": lang,
                "hoster": hoster,
                "attempts": attempts,
                "message": None,
            }

        return {
            "status": "NO_STREAM_FOUND",
            "sources": [],
            "subtitles": [],
            "language": lang,
            "attempts": attempts,
            "message": "Every configured hoster failed for this episode.",
        }

    return cached(cache_key, SOURCE_TTL_SECONDS, load)

"""CineVault AnimeTosho DDL resolver sidecar.

AnimeTosho indexes releases and links to free DDL mirrors (GoFile,
BuzzHeavier, AkiraBox, MultiUp). Those mirrors are not simple file hosts:
they gate downloads behind a JS challenge, a Cloudflare Turnstile, or an SPA
that assembles mirror links at runtime. A plain HTTP client cannot turn a
mirror page into a range-capable video URL, so this sidecar drives a real
headless Chromium through `patchright` (a Playwright fork with stealth
patches) and returns the first direct media URL it can observe.

Design notes
------------
* Internal-only: every endpoint requires `X-Internal-Token` to match
  `ANIMETOSHO_RESOLVER_INTERNAL_TOKEN` (>= 16 chars). The container publishes
  no host port; only `cinevault-backend` reaches it on the private network.
* Never fabricates URLs: only URLs observed in the page, in a network
  response, or returned by a host API are ever returned.
* Fault isolated: a broken browser/host reports a structured error instead of
  crashing the process. Health reports browser availability.
* The container is expected to share the AniWorld VPN network namespace
  (`network_mode: service:cinevault-aniworld-vpn`) because several free hosts
  rate-limit or block datacenter IP ranges.
"""

from __future__ import annotations

import ipaddress
import os
import re
import secrets
import socket
import threading
import time
from typing import Any
from urllib.parse import urlparse

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import JSONResponse, StreamingResponse

try:  # curl_cffi is used for the lightweight API paths + streaming proxy
    from curl_cffi import requests as cffi_requests
except Exception:  # noqa: BLE001 - health will report the missing dependency
    cffi_requests = None  # type: ignore[assignment]

try:
    from patchright.sync_api import TimeoutError as PlaywrightTimeoutError
    from patchright.sync_api import sync_playwright
except Exception:  # noqa: BLE001 - health will report the missing dependency
    sync_playwright = None  # type: ignore[assignment]
    PlaywrightTimeoutError = Exception  # type: ignore[assignment]

# --------------------------------------------------------------------------- #
# Configuration
# --------------------------------------------------------------------------- #

TOKEN = os.environ.get("ANIMETOSHO_RESOLVER_INTERNAL_TOKEN", "").strip()
MIN_TOKEN_LEN = 16
DEV_NO_AUTH = os.environ.get("ANIMETOSHO_RESOLVER_DEV_NO_AUTH", "").lower() in {"1", "true", "yes"}

BROWSER_HEADLESS = os.environ.get("ANIMETOSHO_RESOLVER_HEADLESS", "true").lower() in {"1", "true", "yes"}
NAV_TIMEOUT_MS = int(os.environ.get("ANIMETOSHO_RESOLVER_NAV_TIMEOUT_MS", "45000"))
SETTLE_MS = int(os.environ.get("ANIMETOSHO_RESOLVER_SETTLE_MS", "6000"))
MAX_CONCURRENCY = max(1, int(os.environ.get("ANIMETOSHO_RESOLVER_MAX_CONCURRENCY", "2")))
CACHE_TTL_SECONDS = int(os.environ.get("ANIMETOSHO_RESOLVER_CACHE_SECONDS", "600"))
PROXY_URL = os.environ.get("ANIMETOSHO_RESOLVER_PROXY_URL", "").strip()

SUPPORTED_HOSTS = ("gofile", "buzzheavier", "akirabox", "multiup")

VIDEO_EXTENSIONS = (".mp4", ".mkv", ".webm", ".m4v", ".mov", ".avi")
VIDEO_MIME_MARKERS = ("video/", "application/octet-stream", "application/x-matroska")

app = FastAPI(title="cinevault-animetosho-resolver", version="1.0.0")

_browser_semaphore = threading.BoundedSemaphore(MAX_CONCURRENCY)
_cache: dict[str, tuple[float, dict[str, Any]]] = {}
_cache_lock = threading.Lock()


# --------------------------------------------------------------------------- #
# Auth + cache
# --------------------------------------------------------------------------- #


def require_token(
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> None:
    if DEV_NO_AUTH:
        return
    if len(TOKEN) < MIN_TOKEN_LEN:
        raise HTTPException(
            503,
            f"ANIMETOSHO_RESOLVER_INTERNAL_TOKEN must be set and at least {MIN_TOKEN_LEN} characters",
        )
    if not x_internal_token or not secrets.compare_digest(x_internal_token, TOKEN):
        raise HTTPException(401, "invalid internal token")


def cache_get(key: str) -> dict[str, Any] | None:
    if CACHE_TTL_SECONDS <= 0:
        return None
    now = time.time()
    with _cache_lock:
        hit = _cache.get(key)
        if hit and hit[0] > now:
            return hit[1]
    return None


def cache_put(key: str, value: dict[str, Any]) -> None:
    if CACHE_TTL_SECONDS <= 0:
        return
    with _cache_lock:
        _cache[key] = (time.time() + CACHE_TTL_SECONDS, value)


# GoFile (and some other hosts) bind the direct store URL to the browser's
# session cookie. The resolve response carries that cookie back to the player,
# but the player/relay may not forward it, so keep a server-side map keyed by
# the exact direct URL and fall back to it in the streaming proxy.
_url_cookies: dict[str, tuple[float, str]] = {}
_url_cookies_lock = threading.Lock()
_URL_COOKIE_TTL_SECONDS = 30 * 60


def remember_url_cookie(url: str, cookie: str) -> None:
    if not url or not cookie:
        return
    expires = time.time() + _URL_COOKIE_TTL_SECONDS
    with _url_cookies_lock:
        _url_cookies[url] = (expires, cookie)
        if len(_url_cookies) > 500:
            now = time.time()
            for key, (exp, _) in list(_url_cookies.items()):
                if exp <= now:
                    _url_cookies.pop(key, None)


def recall_url_cookie(url: str) -> str:
    with _url_cookies_lock:
        hit = _url_cookies.get(url)
        if not hit:
            return ""
        expires, cookie = hit
        if expires <= time.time():
            _url_cookies.pop(url, None)
            return ""
        return cookie


def session_cookie_header(session: Any) -> str:
    try:
        cookies = session.context.cookies()
    except Exception:  # noqa: BLE001 - cookie capture is best-effort
        return ""
    parts = []
    for item in cookies or []:
        name = str(item.get("name") or "").strip()
        value = str(item.get("value") or "").strip()
        if name and value:
            parts.append(f"{name}={value}")
    return "; ".join(parts)


# --------------------------------------------------------------------------- #
# SSRF guard
# --------------------------------------------------------------------------- #


def validated_target(target: str) -> str:
    parsed = urlparse(target)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        raise HTTPException(400, "url must be an absolute http(s) URL")
    try:
        infos = socket.getaddrinfo(parsed.hostname, None)
    except socket.gaierror as exc:
        raise HTTPException(400, f"unresolvable host: {exc}")
    for info in infos:
        try:
            ip = ipaddress.ip_address(info[4][0])
        except ValueError:
            continue
        if ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_reserved or ip.is_multicast:
            raise HTTPException(400, "private/loopback addresses are blocked")
    return target


# --------------------------------------------------------------------------- #
# Browser helpers
# --------------------------------------------------------------------------- #


def _looks_like_video(url: str, mime: str = "", disposition: str = "") -> bool:
    lower = (url or "").split("?")[0].lower()
    if any(lower.endswith(ext) for ext in VIDEO_EXTENSIONS):
        return True
    if any(marker in (mime or "").lower() for marker in VIDEO_MIME_MARKERS):
        return True
    if "attachment" in (disposition or "").lower() and any(ext in lower for ext in VIDEO_EXTENSIONS):
        return True
    return False


def _is_http(url: str) -> bool:
    return bool(re.match(r"^https?://", url or "", re.IGNORECASE))


class BrowserSession:
    """One Chromium context shared by all host resolvers in a request."""

    def __init__(self, playwright):
        launch_args = {
            "headless": BROWSER_HEADLESS,
            "args": [
                "--disable-blink-features=AutomationControlled",
                "--no-sandbox",
                "--disable-dev-shm-usage",
            ],
        }
        if PROXY_URL:
            launch_args["proxy"] = {"server": PROXY_URL}
        self.browser = playwright.chromium.launch(**launch_args)
        self.context = self.browser.new_context(
            viewport={"width": 1366, "height": 900},
            user_agent=(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            ),
            locale="en-US",
        )
        self.captured: list[dict[str, Any]] = []
        # Hosts often open the file in a popup; listen there too.
        try:
            self.context.on("page", self._on_new_page)
        except Exception:  # noqa: BLE001 - popup capture is best-effort
            pass

    def _on_new_page(self, page) -> None:
        try:
            page.on("response", self._on_response)
            page.on("download", self._on_download)
        except Exception:  # noqa: BLE001
            pass

    def close(self) -> None:
        for target in (self.context, self.browser):
            try:
                target.close()
            except Exception:  # noqa: BLE001 - best-effort cleanup
                pass

    def _on_response(self, response) -> None:
        try:
            headers = response.headers or {}
            mime = headers.get("content-type", "")
            disposition = headers.get("content-disposition", "")
            url = response.url
            if _is_http(url) and _looks_like_video(url, mime, disposition):
                size = int(headers.get("content-length", "0") or 0)
                self.captured.append({
                    "url": url,
                    "mimeType": mime.split(";")[0].strip(),
                    "sizeBytes": size,
                })
        except Exception:  # noqa: BLE001 - response metadata is best-effort
            pass

    def new_page(self):
        page = self.context.new_page()
        page.on("response", self._on_response)
        try:
            page.on("download", self._on_download)
        except Exception:  # noqa: BLE001 - downloads are best-effort
            pass
        return page

    def _on_download(self, download) -> None:
        try:
            url = str(download.url or "")
            if _is_http(url):
                self.captured.append({"url": url, "mimeType": "", "sizeBytes": 0})
        except Exception:  # noqa: BLE001
            pass

    def settle(self, page, timeout_ms: int | None = None, wait_ms: int | None = None) -> None:
        try:
            page.wait_for_load_state("domcontentloaded", timeout=timeout_ms or NAV_TIMEOUT_MS)
        except PlaywrightTimeoutError:
            pass
        # Give client-side challenges and SPA hydration time to complete.
        page.wait_for_timeout(min(wait_ms if wait_ms is not None else SETTLE_MS, 15000))

    def collect_page_candidates(self, page) -> list[str]:
        urls: list[str] = []
        try:
            anchors = page.eval_on_selector_all(
                "a[href]",
                "els => els.map(e => ({href: e.href, text: (e.innerText || '').trim()}))",
            )
        except Exception:  # noqa: BLE001
            anchors = []
        for anchor in anchors or []:
            href = str(anchor.get("href") or "")
            text = str(anchor.get("text") or "").lower()
            if not _is_http(href):
                continue
            if _looks_like_video(href) or any(word in text for word in ("download", "direct", "mirror", "file")):
                urls.append(href)

        # SPA/JS may fetch the file URL without an anchor; inspect resource timing.
        try:
            resources = page.evaluate(
                "() => performance.getEntriesByType('resource').map(r => r.name)"
            )
        except Exception:  # noqa: BLE001
            resources = []
        for resource in resources or []:
            if _is_http(resource) and _looks_like_video(resource):
                urls.append(resource)

        seen = set()
        ordered = []
        for url in urls:
            if url not in seen:
                seen.add(url)
                ordered.append(url)
        return ordered

    def click_download(self, page) -> None:
        selectors = [
            "a:has-text('Download')",
            "button:has-text('Download')",
            "a:has-text('download')",
            "button:has-text('download')",
            "[data-action='download']",
            ".download-button",
            # Streaming hosts (kwik) gate the file behind a "Continue" button.
            "#btnSubmit",
            "button:has-text('Continue')",
            "a:has-text('Continue')",
        ]
        for selector in selectors:
            try:
                element = page.query_selector(selector)
                if element:
                    element.click(timeout=2500)
                    page.wait_for_timeout(2500)
                    return
            except Exception:  # noqa: BLE001 - try the next selector
                continue


# --------------------------------------------------------------------------- #
# Host resolvers
# --------------------------------------------------------------------------- #


def _probe_media(session: BrowserSession, url: str, referer: str = "https://animetosho.org/") -> dict[str, Any] | None:
    """Verify a candidate URL actually serves media before returning it.

    Captured URLs can include ad banners or interstitials (for example an
    AkiraBox "download" anchor that points at a promo page). A tiny ranged
    request distinguishes a real file from an HTML page, and reusing the
    session cookie keeps hosts such as GoFile happy.
    """
    if cffi_requests is None or not _is_http(url):
        return None
    headers = {
        "Accept": "*/*",
        "Range": "bytes=0-2047",
        "Referer": referer or "https://animetosho.org/",
    }
    cookie = session_cookie_header(session)
    if cookie:
        headers["Cookie"] = cookie
    try:
        resp = cffi_requests.get(
            url,
            headers=headers,
            stream=True,
            timeout=20,
            impersonate="chrome",
            allow_redirects=True,
        )
    except Exception:  # noqa: BLE001 - a failed probe is just a rejected candidate
        return None
    try:
        if resp.status_code not in (200, 206):
            return None
        mime = str(resp.headers.get("content-type") or "").split(";")[0].strip().lower()
        disposition = str(resp.headers.get("content-disposition") or "").lower()
        size = int(resp.headers.get("content-length") or 0)
        final = str(resp.url or url)
        if mime.startswith("text/") or "html" in mime or "json" in mime or "xml" in mime:
            return None
        video_mime = mime.startswith("video/") or "octet-stream" in mime or "matroska" in mime
        video_url = any(ext in final.lower() for ext in VIDEO_EXTENSIONS)
        if "attachment" in disposition and video_url:
            video_mime = True
        # Reject small generic payloads; a real episode is far larger.
        if not video_mime and not video_url:
            return None
        if not video_mime and size and size < 512 * 1024:
            return None
        return {
            "directUrl": final,
            "mimeType": mime,
            "sizeBytes": size,
            "headers": {},
        }
    finally:
        try:
            resp.close()
        except Exception:  # noqa: BLE001
            pass


def _first_captured(session: BrowserSession, page, referer: str = "https://animetosho.org/") -> dict[str, Any] | None:
    ordered: list[dict[str, Any]] = []
    if session.captured:
        ordered = sorted(
            session.captured,
            key=lambda item: item.get("sizeBytes", 0),
            reverse=True,
        )
    seen: set[str] = set()
    for item in ordered:
        url = str(item.get("url") or "")
        if not url or url in seen:
            continue
        seen.add(url)
        probed = _probe_media(session, url, referer=referer)
        if probed:
            return probed
    for url in session.collect_page_candidates(page):
        if not url or url in seen:
            continue
        seen.add(url)
        probed = _probe_media(session, url, referer=referer)
        if probed:
            return probed
    return None


def _looks_like_playlist(url: str, mime: str = "") -> bool:
    lower = (url or "").split("?")[0].lower()
    if lower.endswith(".m3u8"):
        return True
    return "mpegurl" in (mime or "").lower()


def _probe_playlist(session: BrowserSession, url: str, referer: str = "") -> dict[str, Any] | None:
    """Accept an HLS master playlist only when it really starts with #EXTM3U."""
    if cffi_requests is None or not _is_http(url):
        return None
    headers = {"Accept": "application/vnd.apple.mpegurl, application/x-mpegurl, */*"}
    if referer:
        headers["Referer"] = referer
    cookie = session_cookie_header(session)
    if cookie:
        headers["Cookie"] = cookie
    try:
        resp = cffi_requests.get(
            url,
            headers=headers,
            stream=True,
            timeout=20,
            impersonate="chrome",
            allow_redirects=True,
        )
    except Exception:  # noqa: BLE001 - a failed probe is just a rejected candidate
        return None
    try:
        if resp.status_code not in (200, 206):
            return None
        head = b""
        for chunk in resp.iter_content(2048):
            head += chunk
            if len(head) >= 2048:
                break
        text = head.decode("utf-8", "ignore")
        if "#EXTM3U" not in text:
            return None
        return {
            "directUrl": str(resp.url or url),
            "mimeType": "application/vnd.apple.mpegurl",
            "sizeBytes": 0,
            "kind": "hls",
        }
    finally:
        try:
            resp.close()
        except Exception:  # noqa: BLE001
            pass


def _first_media(session: BrowserSession, page, referer: str = "") -> dict[str, Any] | None:
    """Prefer a real HLS playlist, then fall back to a direct video file.

    AnimePahe/kwik serves MP4, Kickassanime serves HLS; supporting both keeps a
    single resolver endpoint useful for every streaming host.
    """
    seen: set[str] = set()
    for item in session.captured:
        url = str(item.get("url") or "")
        if not url or url in seen or not _looks_like_playlist(url, str(item.get("mimeType") or "")):
            continue
        seen.add(url)
        probed = _probe_playlist(session, url, referer=referer)
        if probed:
            return probed

    for url in session.collect_page_candidates(page):
        if not url or url in seen or not _looks_like_playlist(url):
            continue
        seen.add(url)
        probed = _probe_playlist(session, url, referer=referer)
        if probed:
            return probed

    file_result = _first_captured(session, page, referer=referer or "https://animetosho.org/")
    if file_result:
        return {**file_result, "kind": "file"}
    return None


def _host_key(url: str) -> str:
    hostname = (urlparse(url).hostname or "").lower()
    if "gofile." in hostname:
        return "gofile"
    if "buzzheavier." in hostname:
        return "buzzheavier"
    if "akirabox." in hostname:
        return "akirabox"
    if "multiup." in hostname:
        return "multiup"
    return ""


def _resolve_with_browser(session: BrowserSession, host: str, url: str, depth: int = 0) -> dict[str, Any]:
    page = session.new_page()
    try:
        page.goto(url, wait_until="domcontentloaded", timeout=NAV_TIMEOUT_MS, referer="https://animetosho.org/")
        session.settle(page)

        if host == "gofile":
            # The GoFile frontend computes a short-lived `wt` token in JS and
            # then calls /contents/{id}. Click the download control so the page
            # actually requests the store URL the listeners capture.
            session.click_download(page)
            page.wait_for_timeout(4000)
            result = _first_captured(session, page)
            if result:
                return result
            # Fallback: read the content id and ask the page itself to fetch it,
            # reusing the cookies + JS-computed token already present.
            match = re.search(r"gofile\.io/(?:d|contents)/([A-Za-z0-9_-]+)", url)
            if match:
                content_id = match.group(1)
                try:
                    data = page.evaluate(
                        """async (id) => {
                            const wt = (window.localStorage.getItem('wt')
                                || window.sessionStorage.getItem('wt')
                                || '');
                            const url = 'https://api.gofile.io/contents/' + id
                                + (wt ? ('?wt=' + encodeURIComponent(wt)) : '');
                            const resp = await fetch(url, {credentials: 'include'});
                            return await resp.json();
                        }""",
                        content_id,
                    )
                    direct = _gofile_pick_direct(data)
                    if direct:
                        return direct
                except Exception:  # noqa: BLE001
                    pass
            return {}

        if host == "buzzheavier":
            # Cloudflare JS challenge: wait until the page leaves the challenge
            # state, then follow the download button.
            for _ in range(4):
                title = (page.title() or "").lower()
                if "just a moment" not in title and "attention required" not in title:
                    break
                page.wait_for_timeout(3000)
            session.click_download(page)
            page.wait_for_timeout(4000)
            return _first_captured(session, page) or {}

        if host == "akirabox":
            # Turnstile usually needs a real click. Click the download control,
            # then wait for the signed file URL to appear in a response/anchor.
            session.click_download(page)
            page.wait_for_timeout(5000)
            return _first_captured(session, page) or {}

        if host == "multiup":
            # MultiUp is an SPA that assembles mirror links at runtime. Prefer a
            # real media URL; otherwise follow a mirror to a supported host.
            page.wait_for_timeout(5000)
            candidates = session.collect_page_candidates(page)
            for candidate in candidates:
                if not _looks_like_video(candidate):
                    continue
                probed = _probe_media(session, candidate)
                if probed:
                    return probed
            if depth < 2:
                for candidate in candidates:
                    mirror_host = _host_key(candidate)
                    if mirror_host and mirror_host != "multiup":
                        resolved = _resolve_with_browser(session, mirror_host, candidate, depth + 1)
                        if resolved.get("directUrl"):
                            return resolved
            return {}

        return _first_captured(session, page) or {}
    finally:
        try:
            page.close()
        except Exception:  # noqa: BLE001
            pass


def _gofile_pick_direct(payload: Any) -> dict[str, Any] | None:
    """Pick the largest direct file from a GoFile /contents response."""
    if not isinstance(payload, dict):
        return None
    data = payload.get("data") if isinstance(payload.get("data"), dict) else payload
    if not isinstance(data, dict):
        return None
    children = data.get("children")
    if not isinstance(children, dict):
        return None
    best = None
    best_size = -1
    for child in children.values():
        if not isinstance(child, dict):
            continue
        link = str(child.get("link") or "")
        if not _is_http(link):
            continue
        size = int(child.get("size") or 0)
        if size > best_size:
            best = {
                "directUrl": link,
                "mimeType": str(child.get("mimetype") or ""),
                "sizeBytes": size,
                "headers": {},
            }
            best_size = size
    return best


# --------------------------------------------------------------------------- #
# API
# --------------------------------------------------------------------------- #


@app.get("/")
def root() -> dict[str, Any]:
    return {
        "service": "cinevault-animetosho-resolver",
        "ready": sync_playwright is not None,
        "hosts": list(SUPPORTED_HOSTS),
        "docs": "/docs",
    }


@app.get("/api/animetosho/health")
def health(_: None = Depends(require_token)) -> dict[str, Any]:
    browser_ready = sync_playwright is not None
    http_ready = cffi_requests is not None
    return {
        "status": "healthy" if browser_ready else "unhealthy",
        "ready": browser_ready,
        "browser": browser_ready,
        "httpClient": http_ready,
        "headless": BROWSER_HEADLESS,
        "hosts": list(SUPPORTED_HOSTS),
        "maxConcurrency": MAX_CONCURRENCY,
        "error": None if browser_ready else "patchright is not installed",
    }


@app.post("/api/animetosho/resolve")
def resolve(
    body: dict[str, Any],
    _: None = Depends(require_token),
) -> JSONResponse:
    # Sync handler: FastAPI runs it in a worker thread, so the blocking
    # Playwright/browser work never stalls the event loop.
    host = str(body.get("host") or "").strip().lower()
    url = str(body.get("url") or "").strip()
    if host not in SUPPORTED_HOSTS:
        raise HTTPException(400, f"unsupported host: {host!r}")
    target = validated_target(url)

    cache_key = f"{host}:{target}"
    cached = cache_get(cache_key)
    if cached:
        return JSONResponse(cached)

    if sync_playwright is None:
        raise HTTPException(503, "patchright is not installed")

    if not _browser_semaphore.acquire(timeout=30):
        raise HTTPException(503, "resolver is busy; try again shortly")
    cookie = ""
    try:
        with sync_playwright() as playwright:
            session = BrowserSession(playwright)
            try:
                result = _resolve_with_browser(session, host, target)
                if result and result.get("directUrl"):
                    cookie = session_cookie_header(session)
                    if cookie:
                        result["headers"] = {**(result.get("headers") or {}), "Cookie": cookie}
            finally:
                session.close()
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001 - never crash the process
        raise HTTPException(502, f"resolve failed: {type(exc).__name__}: {exc}")
    finally:
        _browser_semaphore.release()

    if not result or not result.get("directUrl"):
        raise HTTPException(502, f"{host} did not expose a direct media URL")

    payload = {
        "host": host,
        "directUrl": result["directUrl"],
        "mimeType": result.get("mimeType") or "",
        "sizeBytes": int(result.get("sizeBytes") or 0),
        # A plausible referer helps CDN edges that reject bare requests. The
        # backend relay forwards this to the resolver's streaming proxy.
        "headers": result.get("headers") or {"Referer": "https://animetosho.org/"},
        "mirror": bool(result.get("mirror")),
        "resolvedAt": int(time.time()),
    }
    if not payload["mirror"]:
        cache_put(cache_key, payload)
    remember_url_cookie(payload["directUrl"], cookie)
    return JSONResponse(payload)


# --------------------------------------------------------------------------- #
# Streaming proxy (used by the backend relay for hosts that bind the egress IP)
# --------------------------------------------------------------------------- #

_FETCH_FORWARD_HEADERS = (
    "content-type",
    "content-length",
    "content-range",
    "accept-ranges",
    "cache-control",
    "etag",
    "last-modified",
)


@app.get("/api/animetosho/fetch")
def fetch(
    request: Request,
    url: str = Query(""),
    referer: str = Query(""),
    cookie: str = Query(""),
    _: None = Depends(require_token),
) -> StreamingResponse:
    if cffi_requests is None:
        raise HTTPException(503, "curl_cffi is not installed")
    target = validated_target(url.strip())

    headers = {"Accept": "*/*"}
    if request.headers.get("range"):
        headers["Range"] = request.headers["range"]
    if referer:
        headers["Referer"] = referer
    if not cookie:
        cookie = recall_url_cookie(target)
    if cookie:
        headers["Cookie"] = cookie

    try:
        upstream = cffi_requests.get(
            target,
            headers=headers,
            stream=True,
            timeout=60,
            impersonate="chrome",
            allow_redirects=True,
        )
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(502, f"upstream fetch failed: {type(exc).__name__}: {exc}")

    if upstream.status_code in (401, 403):
        try:
            upstream.close()
        except Exception:  # noqa: BLE001
            pass
        raise HTTPException(502, f"upstream rejected the request with HTTP {upstream.status_code}")

    # A stale/expired DDL URL often answers 200 with an HTML interstitial.
    # Never stream that to ExoPlayer; surface a 502 so the provider can fall
    # back to another mirror or the torrent bridge.
    upstream_type = str(upstream.headers.get("content-type") or "").lower()
    if upstream_type.startswith("text/html") and _looks_like_video(target):
        try:
            upstream.close()
        except Exception:  # noqa: BLE001
            pass
        raise HTTPException(502, "upstream returned an HTML page instead of media")

    response_headers = {}
    for name in _FETCH_FORWARD_HEADERS:
        value = upstream.headers.get(name)
        if value:
            response_headers[name] = value
    response_headers["X-Upstream-Url"] = str(getattr(upstream, "url", "") or target)

    def iterator():
        try:
            for chunk in upstream.iter_content(65536):
                if chunk:
                    yield chunk
        finally:
            try:
                upstream.close()
            except Exception:  # noqa: BLE001
                pass

    return StreamingResponse(iterator(), status_code=upstream.status_code, headers=response_headers)


# --------------------------------------------------------------------------- #
# Generic web pipeline (AnimePahe / Kickassanime)
#
# These endpoints reuse the same browser + curl_cffi machinery but keep a small
# cookie cache so a Cloudflare clearance obtained on one call (search) is reused
# by the next (episode list / play page) without a full challenge per request.
# --------------------------------------------------------------------------- #

_WEB_COOKIE_TTL_SECONDS = 30 * 60
_web_cookies: dict[str, tuple[float, list[dict[str, Any]]]] = {}
_web_cookies_lock = threading.Lock()


def _origin_key(url: str) -> str:
    parsed = urlparse(url or "")
    return f"{parsed.scheme}://{parsed.netloc}" if parsed.scheme and parsed.netloc else ""


def _restore_web_cookies(session: BrowserSession, key: str) -> None:
    if not key:
        return
    with _web_cookies_lock:
        entry = _web_cookies.get(key)
        if not entry:
            return
        saved_at, cookies = entry
        if time.time() - saved_at > _WEB_COOKIE_TTL_SECONDS:
            _web_cookies.pop(key, None)
            return
    try:
        session.context.add_cookies(cookies)
    except Exception:  # noqa: BLE001 - restored cookies are best-effort
        pass


def _save_web_cookies(session: BrowserSession, key: str) -> None:
    if not key:
        return
    try:
        cookies = session.context.cookies()
    except Exception:  # noqa: BLE001
        return
    if not cookies:
        return
    with _web_cookies_lock:
        _web_cookies[key] = (time.time(), cookies)


@app.post("/api/web/health")
def web_health(_: None = Depends(require_token)) -> dict[str, Any]:
    browser_ready = sync_playwright is not None
    return {
        "status": "healthy" if browser_ready else "unhealthy",
        "ready": browser_ready,
        "browser": browser_ready,
        "httpClient": cffi_requests is not None,
        "headless": BROWSER_HEADLESS,
        "maxConcurrency": MAX_CONCURRENCY,
        "error": None if browser_ready else "patchright is not installed",
    }


@app.post("/api/web/http")
def web_http(
    body: dict[str, Any],
    _: None = Depends(require_token),
) -> JSONResponse:
    """Fetch a URL *through a warmed-up browser context* and return its body.

    AnimePahe exposes JSON endpoints (`/api?m=search`, `/api?m=release`) and an
    HTML play page, all behind Cloudflare. A plain HTTP client gets a challenge
    page, so the request is issued from the page context after visiting the
    site (same-origin, credentials included). Returns text, never parsed data,
    so the provider can decide how to interpret it.
    """
    url = validated_target(str(body.get("url") or "").strip())
    referer = str(body.get("referer") or "").strip()
    if referer:
        referer = validated_target(referer)
    warm_ms = max(0, min(int(body.get("warmMs") or 1500), 15000))
    max_chars = max(1024, min(int(body.get("maxChars") or 600000), 2_000_000))

    if sync_playwright is None:
        raise HTTPException(503, "patchright is not installed")
    if not _browser_semaphore.acquire(timeout=30):
        raise HTTPException(503, "resolver is busy; try again shortly")

    result: dict[str, Any] = {"status": 0, "finalUrl": url, "contentType": "", "text": ""}
    try:
        with sync_playwright() as playwright:
            session = BrowserSession(playwright)
            page = session.new_page()
            try:
                origin = _origin_key(referer or url)
                _restore_web_cookies(session, origin)
                if referer:
                    try:
                        page.goto(referer, wait_until="domcontentloaded", timeout=NAV_TIMEOUT_MS)
                        session.settle(page, wait_ms=warm_ms)
                    except Exception:  # noqa: BLE001 - warm-up is best-effort
                        pass
                try:
                    fetched = page.evaluate(
                        """async (target) => {
                            const resp = await fetch(target, { credentials: 'include' });
                            const text = await resp.text();
                            return {
                                status: resp.status,
                                text,
                                contentType: resp.headers.get('content-type') || ''
                            };
                        }""",
                        url,
                    )
                    if isinstance(fetched, dict) and fetched.get("text"):
                        result = {
                            "status": int(fetched.get("status") or 0),
                            "finalUrl": url,
                            "contentType": str(fetched.get("contentType") or ""),
                            "text": str(fetched.get("text") or "")[:max_chars],
                        }
                except Exception:  # noqa: BLE001 - fall back to navigation
                    pass

                if not result["text"]:
                    page.goto(url, wait_until="domcontentloaded", timeout=NAV_TIMEOUT_MS)
                    session.settle(page, wait_ms=800)
                    text = page.evaluate("() => (document.body ? document.body.innerText : '')")
                    result = {
                        "status": 200,
                        "finalUrl": str(page.url or url),
                        "contentType": "",
                        "text": str(text or "")[:max_chars],
                    }
                _save_web_cookies(session, origin)
            finally:
                try:
                    page.close()
                except Exception:  # noqa: BLE001
                    pass
                session.close()
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001 - never crash the process
        raise HTTPException(502, f"web fetch failed: {type(exc).__name__}: {exc}")
    finally:
        _browser_semaphore.release()

    return JSONResponse(result)


@app.post("/api/web/resolve")
def web_resolve(
    body: dict[str, Any],
    _: None = Depends(require_token),
) -> JSONResponse:
    """Open an arbitrary page and return the first direct MP4 or HLS playlist."""
    url = validated_target(str(body.get("url") or "").strip())
    referer = str(body.get("referer") or "").strip()
    if referer:
        referer = validated_target(referer)

    cache_key = f"web:{url}"
    cached = cache_get(cache_key)
    if cached:
        return JSONResponse(cached)

    if sync_playwright is None:
        raise HTTPException(503, "patchright is not installed")
    if not _browser_semaphore.acquire(timeout=30):
        raise HTTPException(503, "resolver is busy; try again shortly")

    result: dict[str, Any] = {}
    cookie = ""
    try:
        with sync_playwright() as playwright:
            session = BrowserSession(playwright)
            page = session.new_page()
            try:
                origin = _origin_key(referer or url)
                _restore_web_cookies(session, origin)
                goto_kwargs: dict[str, Any] = {
                    "wait_until": "domcontentloaded",
                    "timeout": NAV_TIMEOUT_MS,
                }
                if referer:
                    goto_kwargs["referer"] = referer
                page.goto(url, **goto_kwargs)
                session.settle(page, wait_ms=int(body.get("settleMs") or 2500))
                if bool(body.get("clickDownload", True)):
                    session.click_download(page)
                    page.wait_for_timeout(min(int(body.get("waitMs") or 6000), 15000))
                result = _first_media(
                    session,
                    page,
                    referer=str(page.url or referer or url),
                ) or {}
                _save_web_cookies(session, origin)
                cookie = session_cookie_header(session)
            finally:
                try:
                    page.close()
                except Exception:  # noqa: BLE001
                    pass
                session.close()
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001 - never crash the process
        raise HTTPException(502, f"web resolve failed: {type(exc).__name__}: {exc}")
    finally:
        _browser_semaphore.release()

    if not result or not result.get("directUrl"):
        raise HTTPException(502, "web page did not expose a direct media URL")

    payload = {
        "directUrl": result["directUrl"],
        "mimeType": result.get("mimeType") or "",
        "sizeBytes": int(result.get("sizeBytes") or 0),
        "kind": result.get("kind") or "file",
        "headers": result.get("headers") or {},
        "resolvedAt": int(time.time()),
    }
    if cookie:
        payload["headers"] = {**payload["headers"], "Cookie": cookie}
    cache_put(cache_key, payload)
    remember_url_cookie(payload["directUrl"], cookie)
    return JSONResponse(payload)


@app.get("/api/web/fetch")
def web_fetch(
    request: Request,
    url: str = Query(""),
    referer: str = Query(""),
    origin: str = Query(""),
    user_agent: str = Query(""),
    cookie: str = Query(""),
    _: None = Depends(require_token),
) -> StreamingResponse:
    """Range-capable streaming proxy for resolver-extracted media URLs."""
    if cffi_requests is None:
        raise HTTPException(503, "curl_cffi is not installed")
    target = validated_target(url.strip())

    headers = {"Accept": "*/*"}
    if request.headers.get("range"):
        headers["Range"] = request.headers["range"]
    if referer:
        headers["Referer"] = referer
    if origin:
        headers["Origin"] = origin
    if user_agent:
        headers["User-Agent"] = user_agent
    if not cookie:
        cookie = recall_url_cookie(target)
    if cookie:
        headers["Cookie"] = cookie

    try:
        upstream = cffi_requests.get(
            target,
            headers=headers,
            stream=True,
            timeout=60,
            impersonate="chrome",
            allow_redirects=True,
        )
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(502, f"upstream fetch failed: {type(exc).__name__}: {exc}")

    if upstream.status_code in (401, 403):
        try:
            upstream.close()
        except Exception:  # noqa: BLE001
            pass
        raise HTTPException(502, f"upstream rejected the request with HTTP {upstream.status_code}")

    upstream_type = str(upstream.headers.get("content-type") or "").lower()
    if upstream_type.startswith("text/html") and _looks_like_video(target):
        try:
            upstream.close()
        except Exception:  # noqa: BLE001
            pass
        raise HTTPException(502, "upstream returned an HTML page instead of media")

    response_headers = {}
    for name in _FETCH_FORWARD_HEADERS:
        value = upstream.headers.get(name)
        if value:
            response_headers[name] = value
    response_headers["X-Upstream-Url"] = str(getattr(upstream, "url", "") or target)

    def iterator():
        try:
            for chunk in upstream.iter_content(65536):
                if chunk:
                    yield chunk
        finally:
            try:
                upstream.close()
            except Exception:  # noqa: BLE001
                pass

    return StreamingResponse(iterator(), status_code=upstream.status_code, headers=response_headers)

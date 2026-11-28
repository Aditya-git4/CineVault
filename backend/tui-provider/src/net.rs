use std::collections::HashMap;
use std::net::IpAddr;
use std::time::Duration;

use reqwest::Client;
use url::Url;

use crate::models::{NormalizedStreamSource, NormalizedSubtitle};

const SENSITIVE_HEADERS: &[&str] = &[
    "authorization",
    "cookie",
    "set-cookie",
    "x-api-key",
    "proxy-authorization",
    "x-internal-token",
];

/// Builds a hardened HTTP client with strict connect/request timeouts,
/// bounded idle connections, and TLS via rustls (no OpenSSL runtime dependency).
pub fn build_http_client(timeout: Duration) -> Result<Client, reqwest::Error> {
    Client::builder()
        .timeout(timeout)
        .connect_timeout(Duration::from_secs(4))
        .pool_max_idle_per_host(4)
        .redirect(reqwest::redirect::Policy::limited(4))
        .user_agent("CineVault-TuiProvider/0.1")
        .build()
}

/// Validates that a stream or subtitle URL is a safe public HTTP(S) CDN URL.
/// Rejects non-HTTP schemes, loopback, RFC1918 private subnets, and link-local
/// cloud metadata hosts (e.g. 169.254.169.254).
pub fn is_safe_public_media_url(raw: &str) -> bool {
    let trimmed = raw.trim();
    let parsed = match Url::parse(trimmed) {
        Ok(u) => u,
        Err(_) => return false,
    };

    if parsed.scheme() != "https" && parsed.scheme() != "http" {
        return false;
    }

    let host = match parsed.host_str() {
        Some(h) if !h.is_empty() => h.to_ascii_lowercase(),
        _ => return false,
    };

    if host == "localhost"
        || host.ends_with(".localhost")
        || host.ends_with(".local")
        || host.ends_with(".internal")
        || host == "metadata.google.internal"
    {
        return false;
    }

    if let Ok(ip) = host.parse::<IpAddr>() {
        return !is_private_or_reserved_ip(ip);
    }

    true
}

fn is_private_or_reserved_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            v4.is_loopback()
                || v4.is_private()
                || v4.is_link_local()
                || v4.is_broadcast()
                || v4.is_documentation()
                || v4.is_unspecified()
                || (v4.octets()[0] == 100 && (v4.octets()[1] & 0b1100_0000) == 64) // CGNAT 100.64.0.0/10
        }
        IpAddr::V6(v6) => {
            v6.is_loopback()
                || v6.is_unspecified()
                || (v6.segments()[0] & 0xfe00) == 0xfc00 // ULA fc00::/7
                || (v6.segments()[0] & 0xffc0) == 0xfe80 // link-local fe80::/10
        }
    }
}

pub fn detect_stream_format(uri: &str, format_hint: &str) -> (&'static str, Option<&'static str>, bool) {
    let clean_uri = uri.split('?').next().unwrap_or(uri).to_ascii_lowercase();
    let combined = format!("{} {}", clean_uri, format_hint.to_ascii_lowercase());

    if combined.contains(".m3u8") || combined.contains("hls") || combined.contains("mpegurl") {
        return ("HLS", Some("application/x-mpegURL"), true);
    }
    if combined.contains(".mpd") || combined.contains("dash") {
        return ("DASH", Some("application/dash+xml"), true);
    }
    if combined.contains(".mp4") || combined.contains("video/mp4") {
        return ("MP4", Some("video/mp4"), true);
    }
    if combined.contains(".webm") || combined.contains("video/webm") {
        return ("WEBM", Some("video/webm"), true);
    }
    if combined.contains(".mkv") || combined.contains("matroska") {
        return ("MKV", Some("video/x-matroska"), true);
    }
    if combined.contains("magnet:")
        || combined.contains(".torrent")
        || combined.contains(".flv")
        || combined.contains(".wmv")
        || combined.contains(".avi")
    {
        return ("UNSUPPORTED", None, false);
    }
    ("UNKNOWN", None, true)
}

pub fn looks_drm_protected(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    lower.contains("widevine")
        || lower.contains("playready")
        || lower.contains("fairplay")
        || lower.contains("drm")
        || lower.contains("license_url")
        || lower.contains("licenseurl")
}

pub fn normalize_quality(raw: &str) -> (String, u32) {
    let lower = raw.trim().to_ascii_lowercase();
    if lower.contains("2160") || lower.contains("4k") || lower.contains("uhd") {
        return ("4K".to_string(), 2160);
    }
    if lower.contains("1080") || lower.contains("fhd") {
        return ("1080p".to_string(), 1080);
    }
    if lower.contains("720") || lower.contains("hd") {
        return ("720p".to_string(), 720);
    }
    if lower.contains("480") || lower.contains("sd") {
        return ("480p".to_string(), 480);
    }
    if lower.contains("360") {
        return ("360p".to_string(), 360);
    }
    let clean = raw.trim();
    if clean.is_empty() {
        ("Auto".to_string(), 0)
    } else {
        (clean.to_string(), 0)
    }
}

pub fn sanitize_outbound_headers(headers: HashMap<String, String>) -> HashMap<String, String> {
    headers
        .into_iter()
        .filter(|(k, v)| {
            let key = k.trim().to_ascii_lowercase();
            !key.is_empty()
                && !v.trim().is_empty()
                && !SENSITIVE_HEADERS.contains(&key.as_str())
        })
        .collect()
}

pub fn detect_subtitle_mime(url: &str) -> &'static str {
    let clean = url.split('?').next().unwrap_or(url).to_ascii_lowercase();
    if clean.ends_with(".srt") {
        "application/x-subrip"
    } else if clean.ends_with(".ass") || clean.ends_with(".ssa") {
        "text/x-ssa"
    } else if clean.ends_with(".ttml") || clean.ends_with(".xml") {
        "application/ttml+xml"
    } else {
        "text/vtt"
    }
}

pub fn build_normalized_source(
    provider_display: &str,
    source_provider_id: &str,
    uri: String,
    format_hint: &str,
    quality_raw: &str,
    audio_language: &str,
    headers: HashMap<String, String>,
    subtitles: Vec<NormalizedSubtitle>,
    is_drm_protected: bool,
    stream_id: String,
) -> Option<NormalizedStreamSource> {
    if !is_safe_public_media_url(&uri) {
        return None;
    }
    let (format, mime_type, format_supported) = detect_stream_format(&uri, format_hint);
    let (quality, height_px) = normalize_quality(quality_raw);
    let safe_headers = sanitize_outbound_headers(headers);
    let safe_subtitles: Vec<NormalizedSubtitle> = subtitles
        .into_iter()
        .filter(|s| is_safe_public_media_url(&s.url))
        .collect();

    Some(NormalizedStreamSource {
        provider: provider_display.to_string(),
        source_provider_id: source_provider_id.to_string(),
        uri,
        format: format.to_string(),
        mime_type: mime_type.map(|m| m.to_string()),
        quality,
        height_px,
        audio_language: if audio_language.trim().is_empty() {
            "Original".to_string()
        } else {
            audio_language.trim().to_string()
        },
        headers: safe_headers,
        subtitles: safe_subtitles,
        is_drm_protected,
        supported: format_supported && !is_drm_protected,
        stream_id,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blocks_private_and_metadata_urls() {
        assert!(!is_safe_public_media_url("http://169.254.169.254/latest/meta-data/"));
        assert!(!is_safe_public_media_url("http://127.0.0.1:8080/health"));
        assert!(!is_safe_public_media_url("http://10.0.0.5/video.mp4"));
        assert!(!is_safe_public_media_url("http://localhost:8090/api/tui/health"));
        assert!(!is_safe_public_media_url("file:///etc/passwd"));
        assert!(is_safe_public_media_url("https://cdn.example.com/hls/master.m3u8"));
    }

    #[test]
    fn strips_sensitive_headers_from_client_payload() {
        let mut h = HashMap::new();
        h.insert("Referer".to_string(), "https://cdn.example.com/".to_string());
        h.insert("Authorization".to_string(), "Bearer secret".to_string());
        h.insert("Cookie".to_string(), "session=xyz".to_string());
        let cleaned = sanitize_outbound_headers(h);
        assert!(cleaned.contains_key("Referer"));
        assert!(!cleaned.contains_key("Authorization"));
        assert!(!cleaned.contains_key("Cookie"));
    }
}

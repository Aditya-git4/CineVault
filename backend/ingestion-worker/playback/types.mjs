/**
 * Shared normalized playback domain types, status constants, format detection,
 * DRM validation, and safe header redaction for CineVault Playback Engine.
 */

export const PLAYBACK_STATUS = Object.freeze({
  AVAILABLE: 'AVAILABLE',
  NOT_RELEASED: 'NOT_RELEASED',
  NO_PROVIDER_MATCH: 'NO_PROVIDER_MATCH',
  NO_STREAM_FOUND: 'NO_STREAM_FOUND',
  AUTHENTICATION_REQUIRED: 'AUTHENTICATION_REQUIRED',
  DRM_PROTECTED: 'DRM_PROTECTED',
  PROVIDER_UNAVAILABLE: 'PROVIDER_UNAVAILABLE',
  UNSUPPORTED_FORMAT: 'UNSUPPORTED_FORMAT',
  PLAYBACK_FAILED: 'PLAYBACK_FAILED'
});

const SENSITIVE_HEADER_KEYS = new Set([
  'authorization',
  'cookie',
  'set-cookie',
  'x-api-key',
  'proxy-authorization'
]);

export function detectStreamFormat(uri = '', formatHint = '', mimeHint = '') {
  const path = String(uri).split('?')[0].toLowerCase();
  const hint = `${formatHint || ''} ${mimeHint || ''}`.toLowerCase();
  const combined = `${path} ${hint}`;

  // Container hints win over codec hints. A release with `format: "mkv"` and
  // `codec: "h264"` must stay MKV; the old code matched `h264` first and
  // mislabelled it MP4.
  if (combined.includes('.m3u8') || /\b(m3u8|hls|mpegurl)\b/.test(hint)) {
    return { format: 'HLS', mimeType: 'application/x-mpegURL', supported: true };
  }
  if (combined.includes('.mpd') || /\bdash\b/.test(hint)) {
    return { format: 'DASH', mimeType: 'application/dash+xml', supported: true };
  }
  if (combined.includes('.mkv') || /\b(mkv|matroska)\b/.test(hint)) {
    return { format: 'MKV', mimeType: 'video/x-matroska', supported: true };
  }
  if (combined.includes('.webm') || /\bwebm\b/.test(hint)) {
    return { format: 'WEBM', mimeType: 'video/webm', supported: true };
  }
  if (
    combined.includes('.mp4') ||
    combined.includes('.m4v') ||
    /\b(mp4|m4v)\b/.test(hint) ||
    hint.includes('video/mp4') ||
    hint.includes('quicktime')
  ) {
    return { format: 'MP4', mimeType: 'video/mp4', supported: true };
  }
  if (
    combined.includes('.flv') ||
    combined.includes('.wmv') ||
    combined.includes('.avi') ||
    combined.includes('.rmvb') ||
    combined.includes('magnet:') ||
    combined.includes('.torrent')
  ) {
    return { format: 'UNSUPPORTED', mimeType: null, supported: false };
  }
  // Codec-only hints (h264/hevc/av1) do not identify the container; let
  // ExoPlayer sniff it instead of guessing wrong.
  return { format: 'UNKNOWN', mimeType: null, supported: true };
}

/**
 * Normalize an arbitrary audio label into a stable audio kind used for
 * audio-aware source ranking: dub | sub | multi | original.
 */
export function deriveAudioKind(audioLanguage = '') {
  const value = String(audioLanguage || '').toLowerCase();
  if (/\bdual[\s-]?audio\b|\bmulti[\s-]?audio\b|\bmuti\b|\bmulti\b(?![\s-]*sub)/.test(value)) return 'multi';
  if (/\bdub\b|\bdubbed\b|english dub/.test(value)) return 'dub';
  if (/\bsub\b|\bsubtitled\b/.test(value)) return 'sub';
  return 'original';
}

const LANGUAGE_CODE_ALIASES = {
  hindi: 'hi',
  hin: 'hi',
  hi: 'hi',
  english: 'en',
  eng: 'en',
  en: 'en',
  tamil: 'ta',
  tam: 'ta',
  telugu: 'te',
  tel: 'te',
  malayalam: 'ml',
  mal: 'ml',
  kannada: 'kn',
  kan: 'kn',
  bengali: 'bn',
  ben: 'bn',
  marathi: 'mr',
  mar: 'mr',
  punjabi: 'pa',
  pan: 'pa',
  gujarati: 'gu',
  guj: 'gu',
  urdu: 'ur',
  urd: 'ur',
  japanese: 'ja',
  jpn: 'ja',
  ja: 'ja',
  korean: 'ko',
  kor: 'ko',
  ko: 'ko',
  chinese: 'zh',
  chi: 'zh',
  zh: 'zh',
  spanish: 'es',
  spa: 'es',
  es: 'es',
  french: 'fr',
  fre: 'fr',
  fr: 'fr',
  german: 'de',
  ger: 'de',
  de: 'de',
  russian: 'ru',
  rus: 'ru',
  ru: 'ru',
  arabic: 'ar',
  ara: 'ar',
  ar: 'ar',
  portuguese: 'pt',
  por: 'pt',
  pt: 'pt',
  italian: 'it',
  ita: 'it',
  it: 'it'
};

/** Normalize a language name/code (e.g. "Hindi", "Hin", "hi") to a 2-letter code. */
export function normalizeLanguageCode(value = '') {
  const key = String(value || '').trim().toLowerCase();
  return LANGUAGE_CODE_ALIASES[key] || '';
}

/**
 * Extract the audio languages a source actually carries. Explicit codes from a
 * provider always win; otherwise the label/title is scanned for language words.
 * `multi` alone is deliberately not expanded to Hindi+English because it could
 * be any pair.
 */
export function deriveAudioLanguages({ audioLanguages = [], audioLanguage = '', audioKind = '', title = '' } = {}) {
  const codes = new Set();
  for (const value of Array.isArray(audioLanguages) ? audioLanguages : []) {
    const code = normalizeLanguageCode(value);
    if (code) codes.add(code);
  }
  const text = `${audioLanguage || ''} ${title || ''}`.toLowerCase();
  if (/\bhindi\b|\bhin\b|🇮🇳/u.test(text)) codes.add('hi');
  if (/\benglish\b|\beng\b|🇬🇧|🇺🇸/u.test(text)) codes.add('en');
  if (String(audioKind || '').toLowerCase() === 'multi' && codes.size === 0) {
    // Unknown dual-audio pair: surface it as multi rather than inventing codes.
  }
  return [...codes];
}

export function languageLabel(code = '') {
  const labels = {
    hi: 'Hindi',
    en: 'English',
    ta: 'Tamil',
    te: 'Telugu',
    ml: 'Malayalam',
    kn: 'Kannada',
    bn: 'Bengali',
    mr: 'Marathi',
    pa: 'Punjabi',
    gu: 'Gujarati',
    ur: 'Urdu',
    ja: 'Japanese',
    ko: 'Korean',
    zh: 'Chinese',
    es: 'Spanish',
    fr: 'French',
    de: 'German',
    ru: 'Russian',
    ar: 'Arabic',
    pt: 'Portuguese',
    it: 'Italian'
  };
  return labels[String(code || '').toLowerCase()] || String(code || '').toUpperCase();
}

export function normalizeQualityLabel(raw = '') {
  const clean = String(raw || '').trim();
  if (!clean) return 'Auto';
  if (/2160|4k|uhd/i.test(clean)) return '4K';
  if (/1080|fhd/i.test(clean)) return '1080p';
  if (/720|hd/i.test(clean)) return '720p';
  if (/480|sd/i.test(clean)) return '480p';
  if (/360/i.test(clean)) return '360p';
  return clean;
}

export function extractHeightPx(qualityLabel = '', explicitHeight = 0) {
  const num = Number(explicitHeight || 0);
  if (num > 0) return num;
  const label = String(qualityLabel || '');
  if (/2160|4k/i.test(label)) return 2160;
  if (/1080/i.test(label)) return 1080;
  if (/720/i.test(label)) return 720;
  if (/480/i.test(label)) return 480;
  if (/360/i.test(label)) return 360;
  const m = label.match(/(\d{3,4})p/i);
  return m ? Number(m[1]) : 0;
}

export function detectSubtitleMimeType(uri = '') {
  const lower = String(uri || '').split('?')[0].toLowerCase();
  if (lower.endsWith('.srt')) return 'application/x-subrip';
  if (lower.endsWith('.ass') || lower.endsWith('.ssa')) return 'text/x-ssa';
  if (lower.endsWith('.ttml') || lower.endsWith('.xml')) return 'application/ttml+xml';
  return 'text/vtt';
}

export function normalizeSource(raw) {
  const uri = String(raw.uri || raw.url || '').trim();
  if (!uri || (!uri.startsWith('http://') && !uri.startsWith('https://'))) return null;
  const detected = detectStreamFormat(uri, raw.format || '', raw.mimeType || '');
  const quality = normalizeQualityLabel(raw.quality || raw.qualityLabel || 'Auto');
  const heightPx = extractHeightPx(quality, raw.heightPx || raw.height || 0);
  const headers = sanitizeHeadersMap(raw.headers);
  const subtitles = Array.isArray(raw.subtitles)
    ? raw.subtitles.map(normalizeSubtitle).filter(Boolean)
    : [];
  const audioLanguage = String(raw.audioLanguage || raw.language || 'Original');
  const audioKind = String(raw.audioKind || deriveAudioKind(audioLanguage)).toLowerCase();
  const audioLanguages = deriveAudioLanguages({
    audioLanguages: raw.audioLanguages,
    audioLanguage,
    audioKind,
    title: raw.audioTitle || ''
  });

  return {
    provider: String(raw.provider || 'unknown'),
    sourceProviderId: String(raw.sourceProviderId || raw.providerId || raw.provider || 'unknown'),
    format: detected.format,
    mimeType: raw.mimeType || detected.mimeType,
    supported: detected.supported && !Boolean(raw.isDrmProtected),
    isDrmProtected: Boolean(raw.isDrmProtected),
    quality,
    heightPx,
    codec: String(raw.codec || ''),
    sizeLabel: String(raw.sizeLabel || raw.size || ''),
    audioLanguage,
    audioKind: ['dub', 'sub', 'multi', 'original'].includes(audioKind) ? audioKind : 'original',
    audioLanguages,
    // `true`/`false` when the bridge probe confirmed or rejected this source;
    // `null` when it was not probed (non-torrent or probe unavailable).
    verified: raw.verified === true ? true : raw.verified === false ? false : null,
    uri,
    headers,
    subtitles,
    streamId: String(raw.streamId || raw.id || ''),
    introSkip: raw.introSkip && Number(raw.introSkip.endSec) > Number(raw.introSkip.startSec)
      ? {
          startSec: Number(raw.introSkip.startSec),
          endSec: Number(raw.introSkip.endSec),
          startMs: Math.round(Number(raw.introSkip.startSec) * 1000),
          endMs: Math.round(Number(raw.introSkip.endSec) * 1000)
        }
      : null
  };
}

export function normalizeSubtitle(raw, index = 0) {
  const url = String(raw?.url || raw?.uri || raw?.file || '').trim();
  if (!url || (!url.startsWith('http://') && !url.startsWith('https://'))) return null;
  const language = String(raw.language || raw.lang || raw.lan || 'en').trim();
  const label = String(raw.label || raw.lanName || raw.name || language || `Subtitle ${index + 1}`).trim();
  return {
    id: String(raw.id || `sub_${language}_${index}`),
    language,
    label,
    url,
    mimeType: String(raw.mimeType || detectSubtitleMimeType(url))
  };
}

export function sanitizeHeadersMap(headers) {
  if (!headers || typeof headers !== 'object') return {};
  const clean = {};
  for (const [k, v] of Object.entries(headers)) {
    const key = String(k || '').trim();
    const val = String(v || '').trim();
    if (key && val) clean[key] = val;
  }
  return clean;
}

export function redactHeadersForLog(headers) {
  if (!headers || typeof headers !== 'object') return {};
  const safe = {};
  for (const [k, v] of Object.entries(headers)) {
    safe[k] = SENSITIVE_HEADER_KEYS.has(k.toLowerCase()) ? '[REDACTED]' : v;
  }
  return safe;
}

export async function fetchWithTimeout(fetchImpl, url, options = {}, timeoutMs = 8000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  // Compose an optional caller signal so a lost race can cancel in-flight work
  // instead of leaving the request running until its own timeout.
  const external = options.signal;
  const onExternalAbort = () => controller.abort();
  if (external) {
    if (external.aborted) controller.abort();
    else external.addEventListener('abort', onExternalAbort, { once: true });
  }
  try {
    return await fetchImpl(url, { ...options, signal: controller.signal });
  } finally {
    clearTimeout(timer);
    if (external) external.removeEventListener('abort', onExternalAbort);
  }
}

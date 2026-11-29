/**
 * Personal Media Service — User-Owned Streams & Authorized Personal Server Items.
 *
 * Strictly separated from public catalogue metadata:
 * - Requires authenticated Firebase user (`uid`).
 * - Stores user-added authorized MP4 / HLS / DASH stream bookmarks in Firestore under
 *   `users/{uid}/personalMedia/{itemId}` (with in-memory fallback only in unit tests).
 * - Optionally aggregates items from the user's configured Jellyfin personal server.
 * - Enforces strict URL validation (only http/https, blocks credentials in URL, blocks
 *   loopback/metadata/private IPs unless explicitly enabled for LAN personal servers,
 *   and sanitizes custom headers against CRLF injection).
 */

import crypto from 'node:crypto';
import { PLAYBACK_STATUS, detectStreamFormat, normalizeSource, normalizeSubtitle } from './types.mjs';

const PRIVATE_OR_METADATA_HOST_PATTERNS = [
  /^localhost$/i,
  /\.local$/i,
  /^127\./,
  /^0\./,
  /^169\.254\./,
  /^10\./,
  /^192\.168\./,
  /^172\.(1[6-9]|2\d|3[01])\./,
  /^::1$/,
  /^\[::1\]$/,
  /^fc[0-9a-f]{2}:/i,
  /^fd[0-9a-f]{2}:/i,
  /^fe80:/i
];

export function validateUserMediaUrl(rawUrl, { allowPrivateUrls = false } = {}) {
  const trimmed = String(rawUrl || '').trim();
  if (!trimmed || trimmed.length > 2000) {
    return { valid: false, reason: 'Stream URL must be between 1 and 2000 characters.' };
  }
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    return { valid: false, reason: 'Invalid URL syntax.' };
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    return { valid: false, reason: 'Only http:// and https:// URLs are permitted.' };
  }
  if (parsed.username || parsed.password) {
    return { valid: false, reason: 'Embedded credentials in URLs are not permitted.' };
  }
  const hostname = parsed.hostname.toLowerCase();
  if (!hostname) {
    return { valid: false, reason: 'URL hostname is missing.' };
  }
  // Always block cloud instance metadata endpoint (169.254.169.254) even if LAN personal URLs are allowed
  if (hostname === '169.254.169.254' || hostname === 'metadata.google.internal') {
    return { valid: false, reason: 'Cloud metadata hostnames are not permitted.' };
  }
  if (!allowPrivateUrls && PRIVATE_OR_METADATA_HOST_PATTERNS.some((re) => re.test(hostname))) {
    return { valid: false, reason: 'Loopback and private network URLs are blocked by default.' };
  }
  return { valid: true, url: parsed.toString() };
}

export function sanitizePersonalHeaders(rawHeaders) {
  if (!rawHeaders || typeof rawHeaders !== 'object' || Array.isArray(rawHeaders)) return {};
  const clean = {};
  let count = 0;
  for (const [k, v] of Object.entries(rawHeaders)) {
    if (count >= 10) break;
    const key = String(k || '').trim();
    const val = String(v || '').trim();
    if (!key || !val) continue;
    if (/[\r\n]/.test(key) || /[\r\n]/.test(val)) continue;
    if (!/^[A-Za-z0-9-]{1,64}$/.test(key)) continue;
    clean[key] = val.slice(0, 512);
    count += 1;
  }
  return clean;
}

export class PersonalMediaService {
  constructor({ db = null, jellyfinProvider = null, allowPrivateUrls = false } = {}) {
    this.db = db;
    this.jellyfinProvider = jellyfinProvider;
    this.allowPrivateUrls = Boolean(allowPrivateUrls);
    // Ephemeral fallback store used only when Firestore is injected as null in local/unit tests
    this.memoryStore = new Map();
  }

  getUserBucket(uid) {
    if (!this.memoryStore.has(uid)) this.memoryStore.set(uid, new Map());
    return this.memoryStore.get(uid);
  }

  async listItems(uid) {
    const userItems = [];
    if (this.db) {
      const snap = await this.db
        .collection('users')
        .doc(uid)
        .collection('personalMedia')
        .orderBy('updatedAt', 'desc')
        .limit(100)
        .get();
      snap.forEach((doc) => {
        const d = doc.data() || {};
        userItems.push({
          id: doc.id,
          sourceKind: 'USER_URL',
          title: String(d.title || 'Untitled'),
          mediaType: String(d.mediaType || 'MOVIE'),
          streamUrl: String(d.streamUrl || ''),
          subtitleUrl: String(d.subtitleUrl || ''),
          subtitleLabel: String(d.subtitleLabel || ''),
          posterUrl: String(d.posterUrl || ''),
          format: String(d.format || 'AUTO'),
          notes: String(d.notes || ''),
          headers: d.headers && typeof d.headers === 'object' ? d.headers : {}
        });
      });
    } else {
      for (const item of this.getUserBucket(uid).values()) {
        userItems.push(item);
      }
    }

    let jellyfinItems = [];
    if (this.jellyfinProvider && this.jellyfinProvider.enabled) {
      try {
        jellyfinItems = await this.jellyfinProvider.listLibraryItems(40);
      } catch {
        jellyfinItems = [];
      }
    }

    return {
      userItems,
      jellyfinItems,
      jellyfinConfigured: Boolean(this.jellyfinProvider?.enabled),
      items: [...userItems, ...jellyfinItems]
    };
  }

  async addItem(uid, payload = {}) {
    const title = String(payload.title || '').trim().slice(0, 200);
    if (!title) {
      return { ok: false, status: 400, error: 'Title is required.' };
    }

    const urlCheck = validateUserMediaUrl(payload.streamUrl, { allowPrivateUrls: this.allowPrivateUrls });
    if (!urlCheck.valid) {
      return { ok: false, status: 400, error: urlCheck.reason };
    }

    const detected = detectStreamFormat(urlCheck.url, payload.format || '', '');
    if (!detected.supported) {
      return { ok: false, status: 400, error: 'Stream format is not supported by Android Media3. Use MP4, HLS (.m3u8), DASH (.mpd), MKV, or WebM.' };
    }

    let cleanSubtitleUrl = '';
    if (payload.subtitleUrl && String(payload.subtitleUrl).trim()) {
      const subCheck = validateUserMediaUrl(payload.subtitleUrl, { allowPrivateUrls: this.allowPrivateUrls });
      if (!subCheck.valid) {
        return { ok: false, status: 400, error: `Subtitle URL invalid: ${subCheck.reason}` };
      }
      cleanSubtitleUrl = subCheck.url;
    }

    let cleanPosterUrl = '';
    if (payload.posterUrl && String(payload.posterUrl).trim()) {
      const posterCheck = validateUserMediaUrl(payload.posterUrl, { allowPrivateUrls: this.allowPrivateUrls });
      if (posterCheck.valid) cleanPosterUrl = posterCheck.url;
    }

    const rawType = String(payload.mediaType || 'MOVIE').toUpperCase();
    const mediaType = ['MOVIE', 'SERIES', 'ANIME'].includes(rawType) ? rawType : 'MOVIE';
    const headers = sanitizePersonalHeaders(payload.headers);
    const id = `pm_${crypto.randomBytes(8).toString('hex')}`;
    const now = new Date();

    const record = {
      userId: uid,
      title,
      mediaType,
      streamUrl: urlCheck.url,
      subtitleUrl: cleanSubtitleUrl,
      subtitleLabel: String(payload.subtitleLabel || (cleanSubtitleUrl ? 'External Subtitles' : '')).trim().slice(0, 80),
      posterUrl: cleanPosterUrl,
      format: detected.format,
      notes: String(payload.notes || '').trim().slice(0, 500),
      headers,
      createdAt: now,
      updatedAt: now
    };

    if (this.db) {
      await this.db.collection('users').doc(uid).collection('personalMedia').doc(id).set(record);
    } else {
      this.getUserBucket(uid).set(id, { id, sourceKind: 'USER_URL', ...record });
    }

    return {
      ok: true,
      status: 201,
      item: {
        id,
        sourceKind: 'USER_URL',
        title: record.title,
        mediaType: record.mediaType,
        streamUrl: record.streamUrl,
        subtitleUrl: record.subtitleUrl,
        subtitleLabel: record.subtitleLabel,
        posterUrl: record.posterUrl,
        format: record.format,
        notes: record.notes,
        headers: record.headers
      }
    };
  }

  async deleteItem(uid, itemId) {
    const cleanId = String(itemId || '').trim();
    if (!/^[A-Za-z0-9_-]{3,128}$/.test(cleanId)) {
      return { ok: false, status: 400, error: 'Invalid personal media item ID.' };
    }
    if (this.db) {
      await this.db.collection('users').doc(uid).collection('personalMedia').doc(cleanId).delete();
    } else {
      this.getUserBucket(uid).delete(cleanId);
    }
    return { ok: true, status: 200, deletedId: cleanId };
  }

  async resolveSource(uid, itemId) {
    const cleanId = String(itemId || '').trim();
    if (!cleanId) {
      return { status: PLAYBACK_STATUS.NO_PROVIDER_MATCH, sources: [], subtitles: [], message: 'Personal media item ID is required.' };
    }

    if (cleanId.startsWith('jellyfin_')) {
      if (!this.jellyfinProvider || !this.jellyfinProvider.enabled) {
        return {
          status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
          sources: [],
          subtitles: [],
          message: 'Jellyfin personal media server is not configured on this backend.'
        };
      }
      return this.jellyfinProvider.resolveItemDirectStream(cleanId);
    }

    let docData = null;
    if (this.db) {
      const snap = await this.db.collection('users').doc(uid).collection('personalMedia').doc(cleanId).get();
      if (snap.exists) docData = snap.data();
    } else {
      docData = this.getUserBucket(uid).get(cleanId) || null;
    }

    if (!docData || !docData.streamUrl) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        message: 'Personal media item not found.'
      };
    }

    const subtitles = [];
    if (docData.subtitleUrl) {
      const normSub = normalizeSubtitle({
        id: `pm_sub_${cleanId}`,
        language: 'en',
        label: docData.subtitleLabel || 'Subtitles',
        url: docData.subtitleUrl
      }, 0);
      if (normSub) subtitles.push(normSub);
    }

    const source = normalizeSource({
      provider: 'Personal Media',
      sourceProviderId: 'personal:direct',
      uri: docData.streamUrl,
      format: docData.format || '',
      quality: 'Direct',
      audioLanguage: 'Original',
      headers: docData.headers || {},
      subtitles,
      streamId: cleanId
    });

    if (!source || !source.supported) {
      return {
        status: PLAYBACK_STATUS.UNSUPPORTED_FORMAT,
        sources: [],
        subtitles: [],
        message: 'Stored personal stream format is not supported by Android Media3.'
      };
    }

    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      state: PLAYBACK_STATUS.AVAILABLE,
      mediaId: cleanId,
      provider: 'Personal Media',
      sources: [source],
      streams: [source],
      subtitles,
      message: null
    };
  }
}

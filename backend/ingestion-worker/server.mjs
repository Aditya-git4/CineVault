import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import { pathToFileURL } from 'node:url';
import { MediaIdMatcher } from './playback/mediaIdMatcher.mjs';
import { MovieBoxProvider } from './playback/providers/movieBoxProvider.mjs';
import { MXPlayerProvider } from './playback/providers/mxPlayerProvider.mjs';
import { AniFlowProvider } from './playback/providers/aniFlowProvider.mjs';
import { HiAnimeProvider } from './playback/providers/hiAnimeProvider.mjs';
import { TuiProvider } from './playback/providers/tuiProvider.mjs';
import { MetadataEnrichmentProvider } from './playback/providers/metadataEnrichmentProvider.mjs';
import { PlaybackHealthMonitor } from './playback/healthMonitor.mjs';
import { PlaybackEngine } from './playback/playbackEngine.mjs';
import { PLAYBACK_STATUS } from './playback/types.mjs';

const DEFAULT_DATABASE_ID = 'ai-studio-android-cinevaul-6c62e230-52e4-4a36-adad-a37e165a878c';

async function initFirebaseSafe(databaseId) {
  try {
    const [{ initializeApp, applicationDefault, getApps }, { getAuth }, { getFirestore }] = await Promise.all([
      import('firebase-admin/app'),
      import('firebase-admin/auth'),
      import('firebase-admin/firestore')
    ]);
    const app = getApps().length > 0
      ? getApps()[0]
      : initializeApp({ credential: applicationDefault() });
    return {
      auth: getAuth(app),
      db: getFirestore(app, databaseId),
      firebaseReady: true
    };
  } catch (err) {
    console.warn(`[CineVault] Firebase Admin unavailable (${err?.message || 'not installed or no credentials'}). Running playback API in stateless mode.`);
    return { auth: null, db: null, firebaseReady: false };
  }
}

function buildCorsHeaders(req, allowedOrigins) {
  const origin = String(req?.headers?.origin || '').trim();
  if (!origin || !allowedOrigins || allowedOrigins.size === 0 || !allowedOrigins.has(origin)) {
    return {};
  }
  return {
    'Access-Control-Allow-Origin': origin,
    Vary: 'Origin',
    'Access-Control-Allow-Headers': 'Authorization, Content-Type',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS'
  };
}

function sendJson(res, statusCode, body, extraHeaders = {}) {
  res.writeHead(statusCode, {
    'Content-Type': 'application/json',
    'Cache-Control': 'no-store',
    ...extraHeaders
  });
  res.end(JSON.stringify(body));
}

async function readJsonBody(req) {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const raw = Buffer.concat(chunks).toString('utf8').trim();
  return raw ? JSON.parse(raw) : {};
}

function extractHintsFromQuery(searchParams) {
  return {
    tmdbId: searchParams.get('tmdbId') || '',
    imdbId: searchParams.get('imdbId') || '',
    anilistId: searchParams.get('anilistId') || '',
    malId: searchParams.get('malId') || '',
    movieboxId: searchParams.get('movieboxId') || '',
    mxplayerId: searchParams.get('mxplayerId') || '',
    hianimeId: searchParams.get('hianimeId') || ''
  };
}

export async function createCineVaultBackend(options = {}) {
  const env = options.env || process.env;
  const databaseId = (options.databaseId || env.FIRESTORE_DATABASE_ID || DEFAULT_DATABASE_ID).trim();
  const ownerEmail = (options.ownerEmail || env.OWNER_EMAIL || 'jaiswaladitya880@gmail.com').trim().toLowerCase();
  const schedulerSecret = (options.schedulerSecret ?? env.SCHEDULER_SECRET ?? '').trim();
  const allowedOrigins = new Set(
    String(env.CORS_ALLOWED_ORIGINS || '')
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
  );

  const fb = options.db !== undefined || options.auth !== undefined
    ? { db: options.db || null, auth: options.auth || null, firebaseReady: Boolean(options.db) }
    : (options.disableFirebase ? { db: null, auth: null, firebaseReady: false } : await initFirebaseSafe(databaseId));

  let ingestor = options.ingestor || null;
  if (!ingestor && fb.db) {
    try {
      const { CatalogueIngestor } = await import('./engine/ingestor.mjs');
      ingestor = new CatalogueIngestor(fb.db);
    } catch (err) {
      console.warn(`[CineVault] CatalogueIngestor unavailable: ${err?.message}`);
    }
  }
  const idMatcher = options.idMatcher || new MediaIdMatcher(fb.db);

  const providers = options.providers || [
    new MovieBoxProvider({
      baseUrl: env.MOVIEBOX_BASE_URL || '',
      authToken: env.MOVIEBOX_AUTH_TOKEN || '',
      fetchImpl: options.fetchImpl
    }),
    new MXPlayerProvider({
      baseUrl: env.MXPLAYER_BASE_URL || '',
      authToken: env.MXPLAYER_AUTH_TOKEN || '',
      fetchImpl: options.fetchImpl
    }),
    new AniFlowProvider({
      baseUrl: env.ANIFLOW_BASE_URL || '',
      authToken: env.ANIFLOW_AUTH_TOKEN || '',
      fetchImpl: options.fetchImpl
    }),
    new HiAnimeProvider({
      baseUrl: env.HIANIME_BASE_URL || '',
      authToken: env.HIANIME_AUTH_TOKEN || '',
      enabled: String(env.HIANIME_ENABLED || '').toLowerCase() === 'true',
      fetchImpl: options.fetchImpl
    }),
    new TuiProvider({
      baseUrl: env.TUI_PROVIDER_BASE_URL || '',
      internalToken: env.TUI_PROVIDER_INTERNAL_TOKEN || '',
      enabled: String(env.TUI_PROVIDER_ENABLED || '').toLowerCase() === 'true',
      fetchImpl: options.fetchImpl
    })
  ];

  const metadataEnrichment = options.metadataEnrichment || new MetadataEnrichmentProvider({
    jikanBaseUrl: env.JIKAN_BASE_URL || 'https://api.jikan.moe/v4',
    streamxBaseUrl: env.STREAMX_BASE_URL || '',
    fetchImpl: options.fetchImpl
  });

  const healthMonitor = options.healthMonitor || new PlaybackHealthMonitor(providers);
  const playbackEngine = options.playbackEngine || new PlaybackEngine({
    providers,
    idMatcher,
    healthMonitor,
    metadataEnrichment
  });

  async function verifyAuthenticatedBearer(req) {
    if (!fb.auth) return null;
    const header = req.headers.authorization || '';
    const match = header.match(/^Bearer\s+(.+)$/i);
    if (!match) return null;
    try {
      return await fb.auth.verifyIdToken(match[1]);
    } catch {
      return null;
    }
  }

  async function verifyOwnerBearer(req) {
    const decoded = await verifyAuthenticatedBearer(req);
    if (decoded && decoded.email_verified === true && decoded.email?.toLowerCase() === ownerEmail) {
      return decoded;
    }
    return null;
  }

  function verifySchedulerSecret(req) {
    if (!schedulerSecret) return false;
    const provided = String(req.headers['x-scheduler-secret'] || '');
    if (provided.length !== schedulerSecret.length) return false;
    return crypto.timingSafeEqual(Buffer.from(provided), Buffer.from(schedulerSecret));
  }

  async function handler(req, res) {
    try {
      const corsHeaders = buildCorsHeaders(req, allowedOrigins);
      if (req.method === 'OPTIONS') {
        res.writeHead(204, corsHeaders);
        return res.end();
      }
      const url = new URL(req.url || '/', 'http://localhost');

      if (req.method === 'GET' && url.pathname === '/health') {
        const providerMap = Object.fromEntries(
          providers.map((p) => [p.providerCode, Boolean(p.enabled && p.isConfigured)])
        );
        const upstreamConfigured = providers.some((p) => p.enabled && p.isConfigured);
        return sendJson(res, 200, {
          status: 'ok',
          service: 'cinevault-backend',
          databaseId,
          firebaseReady: fb.firebaseReady,
          upstreamConfigured,
          metadataProviders: {
            TMDB: Boolean((env.TMDB_API_KEY || env.TMDB_READ_TOKEN || '').trim()),
            ANILIST: true,
            JIKAN: true,
            STREAMX: Boolean((env.STREAMX_BASE_URL || '').trim())
          },
          providers: {
            ANILIST: true,
            TMDB: Boolean((env.TMDB_API_KEY || env.TMDB_READ_TOKEN || '').trim()),
            ...providerMap
          },
          playbackApi: true,
          activeJob: ingestor?.activeControl || null
        });
      }

      if (req.method === 'GET' && url.pathname === '/api/playback/health') {
        const report = await healthMonitor.checkAll();
        return sendJson(res, 200, {
          backendStatus: 'ok',
          firebaseReady: fb.firebaseReady,
          upstreamConfigured: report.enabledProviderCount > 0,
          metadataProviders: {
            TMDB: Boolean((env.TMDB_API_KEY || env.TMDB_READ_TOKEN || '').trim()),
            ANILIST: true,
            JIKAN: true,
            STREAMX: Boolean((env.STREAMX_BASE_URL || '').trim())
          },
          ...report
        });
      }

      if (req.method === 'GET' && url.pathname === '/api/playback/providers') {
        return sendJson(res, 200, {
          providers: healthMonitor.getCachedSummary()
        });
      }

      if (req.method === 'GET' && url.pathname.startsWith('/api/playback/availability/')) {
        const mediaId = decodeURIComponent(url.pathname.slice('/api/playback/availability/'.length));
        if (!mediaId) return sendJson(res, 400, { error: 'mediaId is required.' });
        const result = await playbackEngine.checkAvailability({
          mediaId,
          title: url.searchParams.get('title') || '',
          originalTitle: url.searchParams.get('originalTitle') || '',
          releaseYear: url.searchParams.get('releaseYear') || '',
          releaseDate: url.searchParams.get('releaseDate') || '',
          status: url.searchParams.get('status') || '',
          mediaType: url.searchParams.get('mediaType') || 'MOVIE',
          hints: extractHintsFromQuery(url.searchParams)
        });
        return sendJson(res, 200, result);
      }

      if (req.method === 'GET' && url.pathname.startsWith('/api/playback/sources/')) {
        const mediaId = decodeURIComponent(url.pathname.slice('/api/playback/sources/'.length));
        if (!mediaId) return sendJson(res, 400, { error: 'mediaId is required.' });
        const season = Math.max(0, Number(url.searchParams.get('season') || 0));
        const episode = Math.max(0, Number(url.searchParams.get('episode') || 0));
        const audioPreference = (url.searchParams.get('audio') || 'sub').toLowerCase() === 'dub' ? 'dub' : 'sub';
        const languageId = url.searchParams.get('lang') || '';
        const mediaType = (url.searchParams.get('mediaType') || 'MOVIE').toUpperCase();

        const outcome = await playbackEngine.resolveSources({
          mediaId,
          mediaType,
          season,
          episode,
          audioPreference,
          languageId,
          title: url.searchParams.get('title') || '',
          originalTitle: url.searchParams.get('originalTitle') || '',
          releaseYear: url.searchParams.get('releaseYear') || '',
          hints: extractHintsFromQuery(url.searchParams)
        });

        const statusCode = outcome.status === PLAYBACK_STATUS.AVAILABLE
          ? 200
          : outcome.status === PLAYBACK_STATUS.AUTHENTICATION_REQUIRED || outcome.status === PLAYBACK_STATUS.DRM_PROTECTED
            ? 403
            : outcome.status === PLAYBACK_STATUS.PROVIDER_UNAVAILABLE
              ? 503
              : 404;
        return sendJson(res, statusCode, outcome);
      }

      const seriesMatch = url.pathname.match(/^\/api\/playback\/series\/([^/]+)\/(seasons|episodes)$/);
      if (req.method === 'GET' && seriesMatch) {
        const mediaId = decodeURIComponent(seriesMatch[1]);
        const mode = seriesMatch[2];
        const seasonFilter = Number(url.searchParams.get('season') || 0);
        const mediaType = (url.searchParams.get('mediaType') || 'SERIES').toUpperCase();
        const data = await playbackEngine.getSeriesSeasonsAndEpisodes({
          mediaId,
          mediaType,
          hints: extractHintsFromQuery(url.searchParams)
        });
        if (mode === 'seasons') {
          return sendJson(res, 200, {
            mediaId,
            provider: data.provider,
            seasons: data.seasons.map((s) => ({
              seasonNumber: s.seasonNumber,
              episodeCount: s.episodes?.length || 0
            }))
          });
        }
        const filteredSeasons = seasonFilter > 0
          ? data.seasons.filter((s) => Number(s.seasonNumber) === seasonFilter)
          : data.seasons;
        return sendJson(res, 200, {
          mediaId,
          provider: data.provider,
          seasons: filteredSeasons
        });
      }

      if (req.method === 'GET' && url.pathname.startsWith('/api/playback/episodes/')) {
        const mediaId = decodeURIComponent(url.pathname.slice('/api/playback/episodes/'.length));
        const mediaType = (url.searchParams.get('mediaType') || 'SERIES').toUpperCase();
        const data = await playbackEngine.getSeriesSeasonsAndEpisodes({
          mediaId,
          mediaType,
          hints: extractHintsFromQuery(url.searchParams)
        });
        return sendJson(res, 200, data);
      }

      if (req.method === 'GET' && url.pathname.startsWith('/api/metadata/enrich/')) {
        const mediaId = decodeURIComponent(url.pathname.slice('/api/metadata/enrich/'.length));
        const mediaType = (url.searchParams.get('mediaType') || 'MOVIE').toUpperCase();
        const title = url.searchParams.get('title') || '';
        const hints = extractHintsFromQuery(url.searchParams);
        const knownIds = await idMatcher.getKnownExternalIds(mediaId, hints);

        const enrichment = await metadataEnrichment.fetchSupplementaryMetadata({
          title,
          mediaType,
          malId: knownIds.malId || '',
          tmdbId: knownIds.tmdbId || ''
        });
        return sendJson(res, 200, {
          mediaId,
          metadataOnly: true,
          ...enrichment
        });
      }

      if (req.method === 'POST' && url.pathname === '/api/playback/progress') {
        if (!fb.db || !fb.auth) {
          return sendJson(res, 503, { error: 'Firebase Admin is not configured on this server instance.' });
        }
        const user = await verifyAuthenticatedBearer(req);
        if (!user) return sendJson(res, 401, { error: 'Firebase ID token required.' });
        const body = await readJsonBody(req);
        const safeMediaId = String(body.mediaId || '').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 128);
        if (!safeMediaId) return sendJson(res, 400, { error: 'mediaId is required.' });
        const seasonNumber = Math.max(0, Number(body.seasonNumber || 0));
        const episodeNumber = Math.max(0, Number(body.episodeNumber || 0));
        const positionMs = Math.max(0, Number(body.positionMs || 0));
        const durationMs = Math.max(0, Number(body.durationMs || 0));
        const completed = durationMs > 0 && (positionMs / durationMs) >= 0.92;
        const docId = seasonNumber > 0 && episodeNumber > 0
          ? `${safeMediaId}_s${seasonNumber}_e${episodeNumber}`
          : safeMediaId;

        const docRef = fb.db.collection('users').doc(user.uid).collection('watchProgress').doc(docId);
        const existingSnap = await docRef.get();
        const now = new Date();
        const createdAt = existingSnap.exists ? (existingSnap.data()?.createdAt || now) : now;

        await docRef.set({
          userId: user.uid,
          subjectId: safeMediaId,
          title: String(body.title || '').slice(0, 200),
          posterUrl: String(body.posterUrl || '').slice(0, 1000),
          backdropUrl: String(body.backdropUrl || '').slice(0, 1000),
          mediaType: String(body.mediaType || 'MOVIE').toUpperCase(),
          seasonNumber,
          episodeNumber,
          episodeTitle: String(body.episodeTitle || '').slice(0, 200),
          positionMs,
          durationMs,
          completed,
          createdAt,
          updatedAt: now
        }, { merge: true });
        return sendJson(res, 200, { ok: true, id: docId, completed });
      }

      if (req.method === 'POST' && url.pathname === '/sync/trigger') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable without Firestore credentials.' });
        const owner = await verifyOwnerBearer(req);
        if (!owner) return sendJson(res, 403, { error: 'Owner Firebase ID token required.' });
        const body = await readJsonBody(req);
        const result = await ingestor.runBatch({
          provider: String(body.provider || 'ANILIST').toUpperCase(),
          category: String(body.category || 'ANIME').toUpperCase(),
          maxPages: Number(body.maxPages || 3),
          resume: body.resume !== false,
          triggeredByUid: owner.uid
        });
        return sendJson(res, 200, result);
      }

      if (req.method === 'POST' && url.pathname === '/sync/pause') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable.' });
        const owner = await verifyOwnerBearer(req);
        if (!owner) return sendJson(res, 403, { error: 'Owner Firebase ID token required.' });
        return sendJson(res, 200, { status: 'pausing', control: ingestor.requestPause() });
      }

      if (req.method === 'POST' && url.pathname === '/sync/cancel') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable.' });
        const owner = await verifyOwnerBearer(req);
        if (!owner) return sendJson(res, 403, { error: 'Owner Firebase ID token required.' });
        return sendJson(res, 200, { status: 'cancelling', control: ingestor.requestCancel() });
      }

      if (req.method === 'POST' && url.pathname === '/sync/scheduled') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable.' });
        if (!verifySchedulerSecret(req)) return sendJson(res, 403, { error: 'Invalid scheduler secret.' });
        const body = await readJsonBody(req);
        const pages = Math.max(1, Math.min(10, Number(body.maxPagesPerCategory || 2)));
        const plan = [
          { provider: 'ANILIST', category: 'ANIME' },
          ...(env.TMDB_API_KEY || env.TMDB_READ_TOKEN ? [
            { provider: 'TMDB', category: 'MOVIES' },
            { provider: 'TMDB', category: 'TV_SERIES' },
            { provider: 'TMDB', category: 'BOLLYWOOD' },
            { provider: 'TMDB', category: 'KDRAMA' },
            { provider: 'TMDB', category: 'JDRAMA' },
            { provider: 'TMDB', category: 'CDRAMA' },
            { provider: 'TMDB', category: 'DOCUMENTARY' },
            { provider: 'TMDB', category: 'ANIMATION' }
          ] : [])
        ];
        const results = [];
        for (const step of plan) {
          try {
            const r = await ingestor.runBatch({ ...step, maxPages: pages, resume: true, triggeredByUid: 'cloud-scheduler' });
            results.push({ ...step, ok: true, ...r });
          } catch (err) {
            results.push({ ...step, ok: false, error: err.message });
          }
        }
        return sendJson(res, 200, { results });
      }

      return sendJson(res, 404, { error: 'Not found' });
    } catch (err) {
      return sendJson(res, 500, { error: err?.message || 'Internal server error' });
    }
  }

  return {
    handler,
    server: http.createServer(handler),
    playbackEngine,
    healthMonitor,
    providers,
    idMatcher,
    metadataEnrichment
  };
}

const isMain = process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (isMain) {
  if (typeof process.loadEnvFile === 'function' && fs.existsSync('.env')) {
    try {
      process.loadEnvFile('.env');
    } catch {
      // Ignore if .env is unreadable
    }
  }
  const host = (process.env.HOST || '0.0.0.0').trim();
  const port = Number(process.env.PORT || 8080);
  createCineVaultBackend().then(({ server }) => {
    server.listen(port, host, () => {
      console.log(`CineVault Cloud Playback & Ingestion Backend listening on http://${host}:${port}`);
    });
    const shutdown = () => {
      server.close(() => process.exit(0));
    };
    process.on('SIGTERM', shutdown);
    process.on('SIGINT', shutdown);
  });
}

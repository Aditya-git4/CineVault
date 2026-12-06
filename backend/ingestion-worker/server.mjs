import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import { pathToFileURL } from 'node:url';
import { MediaIdMatcher } from './playback/mediaIdMatcher.mjs';
import { MovieBoxProvider } from './playback/providers/movieBoxProvider.mjs';
import { MXPlayerProvider } from './playback/providers/mxPlayerProvider.mjs';
import { AniFlowProvider } from './playback/providers/aniFlowProvider.mjs';
import { HiAnimeProvider } from './playback/providers/hiAnimeProvider.mjs';
import { AniWorldProvider } from './playback/providers/aniWorldProvider.mjs';
import { AnimeToshoProvider } from './playback/providers/animeToshoProvider.mjs';
import { AnimePaheProvider } from './playback/providers/animePaheProvider.mjs';
import { NyaaProvider } from './playback/providers/nyaaProvider.mjs';
import { TorrentioProvider } from './playback/providers/torrentioProvider.mjs';
import { EpisodeNumbering } from './playback/episodeNumbering.mjs';
import { TuiProvider } from './playback/providers/tuiProvider.mjs';
import { JellyfinProvider } from './playback/providers/jellyfinProvider.mjs';
import { MetadataEnrichmentProvider } from './playback/providers/metadataEnrichmentProvider.mjs';
import { PlaybackHealthMonitor } from './playback/healthMonitor.mjs';
import { SourceVerifier } from './playback/sourceVerifier.mjs';
import { PlaybackEngine } from './playback/playbackEngine.mjs';
import { PlaybackRelay } from './playback/relay.mjs';
import { PersonalMediaService } from './playback/personalMediaService.mjs';
import { CatalogueService } from './catalogue/catalogueService.mjs';
import { FixedWindowRateLimiter, extractClientKey } from './playback/rateLimiter.mjs';
import { PLAYBACK_STATUS } from './playback/types.mjs';

const DEFAULT_DATABASE_ID = 'ai-studio-android-cinevaul-6c62e230-52e4-4a36-adad-a37e165a878c';

async function initFirebaseSafe({ databaseId, env = process.env, requirePlaybackAuth = true }) {
  const credPath = String(env.GOOGLE_APPLICATION_CREDENTIALS || '').trim();
  const projectId = String(env.FIREBASE_PROJECT_ID || env.GCLOUD_PROJECT || '').trim();
  const isProduction = String(env.NODE_ENV || '').toLowerCase() === 'production';
  const credentialsConfigured = credPath.length > 0;
  const credentialsFileFound = credentialsConfigured && fs.existsSync(credPath);

  if (credentialsConfigured && !credentialsFileFound) {
    const error = `GOOGLE_APPLICATION_CREDENTIALS file not found at ${credPath}`;
    console.error(`[CineVault] Firebase Admin misconfigured: ${error}`);
    return {
      auth: null,
      db: null,
      firebaseReady: false,
      firebaseStatus: {
        ready: false,
        mode: 'misconfigured',
        projectId: projectId || null,
        databaseId,
        credentialsConfigured: true,
        credentialsFileFound: false,
        error
      }
    };
  }

  try {
    const [{ initializeApp, applicationDefault, cert, getApps }, { getAuth }, { getFirestore }] = await Promise.all([
      import('firebase-admin/app'),
      import('firebase-admin/auth'),
      import('firebase-admin/firestore')
    ]);

    let credential;
    let resolvedProjectId = projectId;
    if (credentialsFileFound) {
      const parsed = JSON.parse(fs.readFileSync(credPath, 'utf8'));
      if (!parsed.client_email || !parsed.private_key) {
        throw new Error('Service account JSON missing required client_email or private_key fields');
      }
      resolvedProjectId = resolvedProjectId || String(parsed.project_id || '').trim();
      credential = cert(parsed);
    } else {
      credential = applicationDefault();
    }

    const appConfig = { credential };
    if (resolvedProjectId) appConfig.projectId = resolvedProjectId;

    const app = getApps().length > 0 ? getApps()[0] : initializeApp(appConfig);
    const auth = getAuth(app);
    const db = getFirestore(app, databaseId);

    // Explicitly verify connectivity only if Firestore client supports listCollections;
    // never silently claim ready if credential initialization failed.
    let verified = true;
    let verifyError = null;
    if (typeof db.listCollections === 'function') {
      try {
        await Promise.race([
          db.listCollections(),
          new Promise((_, reject) => setTimeout(() => reject(new Error('Firestore connectivity check timed out')), 4000))
        ]);
      } catch (pingErr) {
        verified = false;
        verifyError = pingErr?.message || 'Firestore connectivity verification failed';
        console.warn(`[CineVault] Firebase Admin initialized but Firestore connectivity check failed: ${verifyError}`);
      }
    }

    return {
      auth,
      db: verified ? db : null,
      firebaseReady: verified,
      firebaseStatus: {
        ready: verified,
        mode: verified ? 'connected' : 'error',
        projectId: resolvedProjectId || null,
        databaseId,
        credentialsConfigured,
        credentialsFileFound,
        error: verifyError
      }
    };
  } catch (err) {
    const msg = err?.message || 'Firebase Admin unavailable or missing credentials';
    const mode = (credentialsConfigured || requirePlaybackAuth || isProduction) ? 'misconfigured' : 'stateless';
    console.warn(`[CineVault] Firebase Admin unavailable (${msg}). Mode: ${mode}.`);
    return {
      auth: null,
      db: null,
      firebaseReady: false,
      firebaseStatus: {
        ready: false,
        mode,
        projectId: projectId || null,
        databaseId,
        credentialsConfigured,
        credentialsFileFound,
        error: msg
      }
    };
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
    'Access-Control-Allow-Methods': 'GET, POST, DELETE, OPTIONS'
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

async function readJsonBody(req, maxBytes = 32768) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      const err = new Error('Request body exceeds maximum allowed size.');
      err.statusCode = 413;
      throw err;
    }
    chunks.push(chunk);
  }
  const raw = Buffer.concat(chunks).toString('utf8').trim();
  if (!raw) return {};
  try {
    return JSON.parse(raw);
  } catch {
    const err = new Error('Invalid JSON payload.');
    err.statusCode = 400;
    throw err;
  }
}

function extractHintsFromQuery(searchParams) {
  return {
    tmdbId: searchParams.get('tmdbId') || '',
    imdbId: searchParams.get('imdbId') || '',
    anilistId: searchParams.get('anilistId') || '',
    malId: searchParams.get('malId') || '',
    movieboxId: searchParams.get('movieboxId') || '',
    mxplayerId: searchParams.get('mxplayerId') || '',
    hianimeId: searchParams.get('hianimeId') || '',
    aniworldId: searchParams.get('aniworldId') || '',
    alternateTitles: searchParams.getAll('alternateTitles').filter(Boolean)
  };
}

/**
 * `audio` is `sub`/`dub` for anime and `hi`/`en`/`dual`/`auto` for
 * movies/series. Unknown values fall back to the historical `sub` default.
 */
function normalizeAudioPreference(raw) {
  const value = String(raw || '').trim().toLowerCase();
  if (value === 'multi') return 'dual';
  if (['sub', 'dub', 'dual', 'auto'].includes(value)) return value;
  if (/^[a-z]{2}$/.test(value)) return value;
  return 'sub';
}

export async function createCineVaultBackend(options = {}) {
  const env = options.env || process.env;
  const databaseId = (options.databaseId || env.FIRESTORE_DATABASE_ID || DEFAULT_DATABASE_ID).trim();
  const projectId = (options.projectId || env.FIREBASE_PROJECT_ID || '').trim();
  const ownerEmail = (options.ownerEmail || env.OWNER_EMAIL || 'jaiswaladitya880@gmail.com').trim().toLowerCase();
  const schedulerSecret = (options.schedulerSecret ?? env.SCHEDULER_SECRET ?? '').trim();
  const isProduction = String(env.NODE_ENV || '').toLowerCase() === 'production';
  const requirePlaybackAuth = options.requirePlaybackAuth !== undefined
    ? Boolean(options.requirePlaybackAuth)
    : (String(env.REQUIRE_PLAYBACK_AUTH ?? '').toLowerCase() !== 'false');
  const allowedOrigins = new Set(
    String(env.CORS_ALLOWED_ORIGINS || '')
      .split(',')
      .map((s) => s.trim())
      .filter((origin) => Boolean(origin) && origin !== '*')
  );

  const sourcesRateLimiter = options.sourcesRateLimiter || new FixedWindowRateLimiter({
    windowMs: Number(env.RATE_LIMIT_WINDOW_MS || 60_000),
    maxRequests: Number(env.RATE_LIMIT_MAX_REQUESTS || 30)
  });
  const availabilityRateLimiter = options.availabilityRateLimiter || new FixedWindowRateLimiter({
    windowMs: Number(env.RATE_LIMIT_WINDOW_MS || 60_000),
    maxRequests: Number(env.RATE_LIMIT_AVAILABILITY_MAX_REQUESTS || 60)
  });
  const catalogueRateLimiter = options.catalogueRateLimiter || new FixedWindowRateLimiter({
    windowMs: Number(env.RATE_LIMIT_WINDOW_MS || 60_000),
    maxRequests: Number(env.RATE_LIMIT_CATALOGUE_MAX_REQUESTS || 120)
  });

  let fb;
  if (options.db !== undefined || options.auth !== undefined) {
    let verified = Boolean(options.db);
    let verifyError = options.db ? null : 'Injected without Firestore instance';
    if (options.db && typeof options.db.listCollections === 'function') {
      try {
        await options.db.listCollections();
      } catch (pingErr) {
        verified = false;
        verifyError = pingErr?.message || 'Firestore connectivity verification failed';
      }
    }
    const mode = verified
      ? 'connected'
      : options.db
        ? 'error'
        : requirePlaybackAuth
          ? 'misconfigured'
          : 'stateless';
    fb = {
      db: verified ? options.db : null,
      auth: options.auth || null,
      firebaseReady: verified,
      firebaseStatus: {
        ready: verified,
        mode,
        projectId: projectId || null,
        databaseId,
        credentialsConfigured: Boolean(options.db || options.auth),
        credentialsFileFound: Boolean(options.db || options.auth),
        error: verifyError
      }
    };
  } else if (options.disableFirebase) {
    const mode = (requirePlaybackAuth && isProduction) ? 'misconfigured' : 'stateless';
    fb = {
      db: null,
      auth: null,
      firebaseReady: false,
      firebaseStatus: {
        ready: false,
        mode,
        projectId: projectId || null,
        databaseId,
        credentialsConfigured: false,
        credentialsFileFound: false,
        error: 'Firebase Admin disabled via options'
      }
    };
  } else {
    fb = await initFirebaseSafe({ databaseId, env, requirePlaybackAuth });
  }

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

  // Translates TMDB season/episode ("S23E07") into the absolute episode numbers
  // that release indexes use ("1163"). Inert until TMDB credentials exist.
  const episodeNumbering = new EpisodeNumbering({
    apiKey: env.TMDB_API_KEY || '',
    readToken: env.TMDB_READ_TOKEN || '',
    timeoutMs: Number(env.EPISODE_NUMBERING_TIMEOUT_MS || 8000),
    fetchImpl: options.fetchImpl
  });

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
    new AniWorldProvider({
      baseUrl: env.ANIWORLD_PROVIDER_BASE_URL || '',
      internalToken: env.ANIWORLD_PROVIDER_INTERNAL_TOKEN || '',
      enabled: String(env.ANIWORLD_PROVIDER_ENABLED || '').toLowerCase() === 'true',
      timeoutMs: Number(env.ANIWORLD_PROVIDER_TIMEOUT_MS || 25000),
      fetchImpl: options.fetchImpl
    }),
    new AnimeToshoProvider({
      feedBaseUrl: env.ANIMETOSHO_FEED_BASE_URL || 'https://feed.animetosho.net',
      resolverBaseUrl: env.ANIMETOSHO_RESOLVER_BASE_URL || '',
      resolverToken: env.ANIMETOSHO_RESOLVER_INTERNAL_TOKEN || '',
      torrentBridgeBaseUrl: env.TORRENT_BRIDGE_BASE_URL || '',
      torrentBridgeToken: env.TORRENT_BRIDGE_INTERNAL_TOKEN || '',
      enabled: String(env.ANIMETOSHO_PROVIDER_ENABLED || '').toLowerCase() === 'true',
      timeoutMs: Number(env.ANIMETOSHO_RESOLVER_TIMEOUT_MS || 45000),
      feedTimeoutMs: Number(env.ANIMETOSHO_FEED_TIMEOUT_MS || 12000),
      maxCandidates: Number(env.ANIMETOSHO_MAX_CANDIDATES || 3),
      ddlRaceMs: Number(env.ANIMETOSHO_DDL_RACE_MS || 12000),
      fetchImpl: options.fetchImpl
    }),
    new AnimePaheProvider({
      baseUrl: env.ANIMEPAHE_BASE_URL || 'https://animepahe.ng',
      resolverBaseUrl: env.ANIMETOSHO_RESOLVER_BASE_URL || '',
      resolverToken: env.ANIMETOSHO_RESOLVER_INTERNAL_TOKEN || '',
      // Opt-in only: every known AnimePahe domain is Cloudflare-gated and the
      // resolver cannot pass the challenge from a datacenter IP (verified Dec 2
      // 2026: animepahe.pw/.com return "Just a moment", .ng/.ch are fake
      // WordPress mirrors). Leave disabled until a reachable domain exists so
      // it never adds latency to the providers that do work.
      enabled: String(env.ANIMEPAHE_ENABLED || '').toLowerCase() === 'true',
      timeoutMs: Number(env.ANIMEPAHE_TIMEOUT_MS || 40000),
      searchTimeoutMs: Number(env.ANIMEPAHE_SEARCH_TIMEOUT_MS || 15000),
      maxCandidates: Number(env.ANIMEPAHE_MAX_CANDIDATES || 2),
      numbering: episodeNumbering,
      fetchImpl: options.fetchImpl
    }),
    new NyaaProvider({
      baseUrl: env.NYAA_BASE_URL || 'https://nyaa.si',
      torrentBridgeBaseUrl: env.TORRENT_BRIDGE_BASE_URL || '',
      torrentBridgeToken: env.TORRENT_BRIDGE_INTERNAL_TOKEN || '',
      // Torrent fallback: on by default when the bridge exists, opt out with
      // NYAA_ENABLED=false. It is ranked after the DDL providers by the engine.
      enabled: String(env.NYAA_ENABLED ?? 'true').toLowerCase() !== 'false',
      timeoutMs: Number(env.NYAA_TIMEOUT_MS || 15000),
      feedTimeoutMs: Number(env.NYAA_FEED_TIMEOUT_MS || 9000),
      maxCandidates: Number(env.NYAA_MAX_CANDIDATES || 2),
      minSeeders: Number(env.NYAA_MIN_SEEDERS || 1),
      numbering: episodeNumbering,
      fetchImpl: options.fetchImpl
    }),
    new TorrentioProvider({
      baseUrl: env.TORRENTIO_BASE_URL || 'https://torrentio.strem.fun',
      // Movies/series aggregator over ThePirateBay/YTS/1337x/RARBG/EZTV.
      // On by default when the torrent bridge is configured; opt out with
      // TORRENTIO_ENABLED=false. Anime stays with AnimeTosho/Nyaa.
      enabled: String(env.TORRENTIO_ENABLED ?? 'true').toLowerCase() !== 'false',
      torrentBridgeBaseUrl: env.TORRENT_BRIDGE_BASE_URL || '',
      torrentBridgeToken: env.TORRENT_BRIDGE_INTERNAL_TOKEN || '',
      tmdbApiKey: env.TMDB_API_KEY || '',
      tmdbReadToken: env.TMDB_READ_TOKEN || '',
      timeoutMs: Number(env.TORRENTIO_TIMEOUT_MS || 15000),
      maxSources: Number(env.TORRENTIO_MAX_SOURCES || 8),
      minSeeders: Number(env.TORRENTIO_MIN_SEEDERS || 1),
      maxSizeMb: Number(env.TORRENTIO_MAX_SIZE_MB || 2800),
      qualities: String(env.TORRENTIO_QUALITIES || '720p,1080p')
        .split(',').map((value) => value.trim()).filter(Boolean),
      fetchImpl: options.fetchImpl
    }),
    new TuiProvider({
      baseUrl: env.TUI_PROVIDER_BASE_URL || '',
      internalToken: env.TUI_PROVIDER_INTERNAL_TOKEN || '',
      enabled: String(env.TUI_PROVIDER_ENABLED || '').toLowerCase() === 'true',
      fetchImpl: options.fetchImpl
    }),
    new JellyfinProvider({
      baseUrl: env.JELLYFIN_BASE_URL || '',
      apiKey: env.JELLYFIN_API_KEY || '',
      userId: env.JELLYFIN_USER_ID || '',
      enabled: Boolean((env.JELLYFIN_BASE_URL || '').trim() && (env.JELLYFIN_API_KEY || '').trim()),
      fetchImpl: options.fetchImpl
    })
  ];

  const jellyfinProvider = providers.find((p) => p.id === 'jellyfin') || null;

  const metadataEnrichment = options.metadataEnrichment || new MetadataEnrichmentProvider({
    jikanBaseUrl: env.JIKAN_BASE_URL || 'https://api.jikan.moe/v4',
    streamxBaseUrl: env.STREAMX_BASE_URL || '',
    fetchImpl: options.fetchImpl
  });

  // IP-bound hosters (VOE/Filemoon) only answer the VPN egress that extracted
  // them. Wrap those sources in signed relay URLs served by this process.
  const playbackRelay = options.playbackRelay || new PlaybackRelay({
    secret: env.PLAYBACK_RELAY_SECRET
      || env.ANIWORLD_PROVIDER_INTERNAL_TOKEN
      || env.ANIMETOSHO_RESOLVER_INTERNAL_TOKEN
      || '',
    sidecarBaseUrl: env.ANIWORLD_PROVIDER_BASE_URL || '',
    internalToken: env.ANIWORLD_PROVIDER_INTERNAL_TOKEN || '',
    resolverBaseUrl: env.ANIMETOSHO_RESOLVER_BASE_URL || '',
    resolverToken: env.ANIMETOSHO_RESOLVER_INTERNAL_TOKEN || '',
    torrentBaseUrl: env.TORRENT_BRIDGE_BASE_URL || '',
    torrentToken: env.TORRENT_BRIDGE_INTERNAL_TOKEN || '',
    publicBaseUrl: env.PUBLIC_BASE_URL || '',
    ttlSec: Number(env.PLAYBACK_RELAY_TTL_SECONDS || 21600),
    fetchImpl: options.fetchImpl
  });

  const healthMonitor = options.healthMonitor || new PlaybackHealthMonitor(providers);
  const sourceVerifier = options.sourceVerifier || new SourceVerifier({
    bridgeBaseUrl: env.TORRENT_BRIDGE_BASE_URL || '',
    bridgeToken: env.TORRENT_BRIDGE_INTERNAL_TOKEN || '',
    timeoutMs: Number(env.TORRENT_PROBE_HTTP_TIMEOUT_MS || 15000),
    deadlineMs: Number(env.TORRENT_PROBE_DEADLINE_MS || 14000),
    concurrency: Number(env.TORRENT_PROBE_CONCURRENCY || 4),
    minVerified: Number(env.TORRENT_PROBE_MIN_VERIFIED || 3),
    maxProbe: Number(env.TORRENT_PROBE_MAX_SOURCES || 12)
  });
  const playbackEngine = options.playbackEngine || new PlaybackEngine({
    providers,
    idMatcher,
    healthMonitor,
    metadataEnrichment,
    sourceVerifier,
    // Repeat opens of the same episode are served from a very short cache.
    // 0 disables it; failures are never cached.
    resultCacheTtlMs: Number(env.PLAYBACK_RESULT_CACHE_TTL_MS ?? 60_000)
  });

  const catalogueService = options.catalogueService || new CatalogueService({
    env,
    fetchImpl: options.fetchImpl,
    jikanBaseUrl: env.JIKAN_BASE_URL || 'https://api.jikan.moe/v4'
  });

  const personalMediaService = options.personalMediaService || new PersonalMediaService({
    db: fb.db,
    jellyfinProvider,
    allowPrivateUrls: String(env.PERSONAL_MEDIA_ALLOW_PRIVATE_URLS || '').toLowerCase() === 'true'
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
          firebase: fb.firebaseStatus,
          playbackAuthRequired: requirePlaybackAuth,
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
          catalogueApi: true,
          personalMediaApi: true,
          activeJob: ingestor?.activeControl || null
        }, corsHeaders);
      }

      if (req.method === 'GET' && url.pathname === '/api/playback/health') {
        const report = await healthMonitor.checkAll();
        return sendJson(res, 200, {
          backendStatus: 'ok',
          firebaseReady: fb.firebaseReady,
          firebase: fb.firebaseStatus,
          playbackAuthRequired: requirePlaybackAuth,
          upstreamConfigured: report.enabledProviderCount > 0,
          metadataProviders: {
            TMDB: Boolean((env.TMDB_API_KEY || env.TMDB_READ_TOKEN || '').trim()),
            ANILIST: true,
            JIKAN: true,
            STREAMX: Boolean((env.STREAMX_BASE_URL || '').trim())
          },
          ...report
        }, corsHeaders);
      }

      if (req.method === 'GET' && url.pathname === '/api/playback/providers') {
        return sendJson(res, 200, {
          providers: healthMonitor.getCachedSummary()
        }, corsHeaders);
      }

      // --- Public Unified Catalogue Routes (TMDB Movies, TMDB TV Series, AniList+Jikan Anime) ---
      if (req.method === 'GET' && url.pathname.startsWith('/api/catalogue/')) {
        const catLimit = catalogueRateLimiter.consume(extractClientKey(req));
        if (!catLimit.allowed) {
          return sendJson(res, 429, {
            error: 'Too many catalogue requests. Please slow down.',
            retryAfterSec: catLimit.retryAfterSec
          }, { ...corsHeaders, 'Retry-After': String(catLimit.retryAfterSec) });
        }

        if (url.pathname === '/api/catalogue/home') {
          const data = await catalogueService.getHomeFeed({
            category: url.searchParams.get('category') || 'ALL'
          });
          return sendJson(res, 200, data, corsHeaders);
        }

        if (url.pathname === '/api/catalogue/search') {
          const data = await catalogueService.search({
            q: url.searchParams.get('q') || '',
            type: url.searchParams.get('type') || 'ALL',
            category: url.searchParams.get('category') || 'ALL',
            genre: url.searchParams.get('genre') || '',
            year: url.searchParams.get('year') || '',
            language: url.searchParams.get('language') || '',
            page: Number(url.searchParams.get('page') || 1)
          });
          return sendJson(res, 200, data, corsHeaders);
        }

        if (url.pathname === '/api/catalogue/movies/genres') {
          return sendJson(res, 200, { genres: catalogueService.getMovieGenres() }, corsHeaders);
        }

        if (url.pathname === '/api/catalogue/movies') {
          if (!catalogueService.isTmdbConfigured) {
            return sendJson(res, 503, { error: 'TMDB credentials are not configured on this backend.' }, corsHeaders);
          }
          const data = await catalogueService.listMovies({
            feed: url.searchParams.get('feed') || 'popular',
            genre: url.searchParams.get('genre') || '',
            year: url.searchParams.get('year') || '',
            language: url.searchParams.get('language') || '',
            page: Number(url.searchParams.get('page') || 1)
          });
          return sendJson(res, 200, data, corsHeaders);
        }

        const movieDetailMatch = url.pathname.match(/^\/api\/catalogue\/movies\/([^/]+)$/);
        if (movieDetailMatch) {
          if (!catalogueService.isTmdbConfigured) {
            return sendJson(res, 503, { error: 'TMDB credentials are not configured on this backend.' }, corsHeaders);
          }
          try {
            const detail = await catalogueService.getMovieDetail(decodeURIComponent(movieDetailMatch[1]));
            return sendJson(res, 200, detail, corsHeaders);
          } catch (err) {
            const status = /Invalid/i.test(err?.message || '') ? 400 : 404;
            return sendJson(res, status, { error: err?.message || 'Movie not found.' }, corsHeaders);
          }
        }

        if (url.pathname === '/api/catalogue/tv/genres') {
          return sendJson(res, 200, { genres: catalogueService.getTvGenres() }, corsHeaders);
        }

        if (url.pathname === '/api/catalogue/tv') {
          if (!catalogueService.isTmdbConfigured) {
            return sendJson(res, 503, { error: 'TMDB credentials are not configured on this backend.' }, corsHeaders);
          }
          const data = await catalogueService.listTvSeries({
            feed: url.searchParams.get('feed') || 'popular',
            genre: url.searchParams.get('genre') || '',
            year: url.searchParams.get('year') || '',
            language: url.searchParams.get('language') || '',
            originCountry: url.searchParams.get('originCountry') || '',
            excludeGenres: url.searchParams.get('excludeGenres') || '',
            page: Number(url.searchParams.get('page') || 1)
          });
          return sendJson(res, 200, data, corsHeaders);
        }

        const tvSeasonMatch = url.pathname.match(/^\/api\/catalogue\/tv\/([^/]+)\/season\/(\d+)$/);
        if (tvSeasonMatch) {
          if (!catalogueService.isTmdbConfigured) {
            return sendJson(res, 503, { error: 'TMDB credentials are not configured on this backend.' }, corsHeaders);
          }
          try {
            const seasonData = await catalogueService.getTvSeasonEpisodes(
              decodeURIComponent(tvSeasonMatch[1]),
              Number(tvSeasonMatch[2])
            );
            return sendJson(res, 200, seasonData, corsHeaders);
          } catch (err) {
            const status = /Invalid/i.test(err?.message || '') ? 400 : 404;
            return sendJson(res, status, { error: err?.message || 'TV season not found.' }, corsHeaders);
          }
        }

        const tvDetailMatch = url.pathname.match(/^\/api\/catalogue\/tv\/([^/]+)$/);
        if (tvDetailMatch) {
          if (!catalogueService.isTmdbConfigured) {
            return sendJson(res, 503, { error: 'TMDB credentials are not configured on this backend.' }, corsHeaders);
          }
          try {
            const detail = await catalogueService.getTvDetail(decodeURIComponent(tvDetailMatch[1]));
            return sendJson(res, 200, detail, corsHeaders);
          } catch (err) {
            const status = /Invalid/i.test(err?.message || '') ? 400 : 404;
            return sendJson(res, status, { error: err?.message || 'TV series not found.' }, corsHeaders);
          }
        }

        if (url.pathname === '/api/catalogue/anime') {
          const data = await catalogueService.listAnime({
            feed: url.searchParams.get('feed') || 'trending',
            genre: url.searchParams.get('genre') || '',
            year: url.searchParams.get('year') || '',
            season: url.searchParams.get('season') || '',
            page: Number(url.searchParams.get('page') || 1)
          });
          return sendJson(res, 200, data, corsHeaders);
        }

        const animeDetailMatch = url.pathname.match(/^\/api\/catalogue\/anime\/([^/]+)$/);
        if (animeDetailMatch) {
          try {
            const detail = await catalogueService.getAnimeDetail(decodeURIComponent(animeDetailMatch[1]));
            return sendJson(res, 200, detail, corsHeaders);
          } catch (err) {
            const status = /Invalid/i.test(err?.message || '') ? 400 : 404;
            return sendJson(res, status, { error: err?.message || 'Anime not found.' }, corsHeaders);
          }
        }
      }

      // --- Authenticated Personal Media Routes (User-Owned Streams & Authorized Jellyfin) ---
      if (url.pathname.startsWith('/api/personal-media/')) {
        if (!fb.auth) {
          return sendJson(res, 503, {
            status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
            error: 'Firebase Auth is not initialized on this server; personal media requires valid Firebase authentication.'
          }, corsHeaders);
        }
        const user = await verifyAuthenticatedBearer(req);
        if (!user || !user.uid) {
          return sendJson(res, 401, {
            status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
            error: 'Valid Firebase ID token is required for personal media access.'
          }, corsHeaders);
        }

        const pmLimit = sourcesRateLimiter.consume(extractClientKey(req, user.uid));
        if (!pmLimit.allowed) {
          return sendJson(res, 429, {
            error: 'Too many personal media requests. Please wait before retrying.',
            retryAfterSec: pmLimit.retryAfterSec
          }, { ...corsHeaders, 'Retry-After': String(pmLimit.retryAfterSec) });
        }

        if (req.method === 'GET' && url.pathname === '/api/personal-media/items') {
          const data = await personalMediaService.listItems(user.uid);
          return sendJson(res, 200, data, corsHeaders);
        }

        if (req.method === 'POST' && url.pathname === '/api/personal-media/items') {
          const body = await readJsonBody(req, 32768);
          const result = await personalMediaService.addItem(user.uid, body);
          return sendJson(res, result.status || (result.ok ? 201 : 400), result, corsHeaders);
        }

        const pmDeleteMatch = url.pathname.match(/^\/api\/personal-media\/items\/([^/]+)$/);
        if (req.method === 'DELETE' && pmDeleteMatch) {
          const itemId = decodeURIComponent(pmDeleteMatch[1]);
          const result = await personalMediaService.deleteItem(user.uid, itemId);
          return sendJson(res, result.status || (result.ok ? 200 : 400), result, corsHeaders);
        }

        const pmSourceMatch = url.pathname.match(/^\/api\/personal-media\/sources\/([^/]+)$/);
        if (req.method === 'GET' && pmSourceMatch) {
          const itemId = decodeURIComponent(pmSourceMatch[1]);
          const outcome = await personalMediaService.resolveSource(user.uid, itemId);
          const statusCode = outcome.status === PLAYBACK_STATUS.AVAILABLE
            ? 200
            : outcome.status === PLAYBACK_STATUS.PROVIDER_UNAVAILABLE
              ? 503
              : 404;
          return sendJson(res, statusCode, outcome, corsHeaders);
        }
      }

      if ((req.method === 'GET' || req.method === 'HEAD') && url.pathname === '/api/playback/relay') {
        const target = playbackRelay.verify(
          url.searchParams.get('u') || '',
          url.searchParams.get('e') || '',
          url.searchParams.get('s') || ''
        );
        if (!target) {
          return sendJson(res, 403, { error: 'Invalid or expired relay signature.' }, corsHeaders);
        }
        return playbackRelay.proxy(req, res, target, corsHeaders);
      }

      if (req.method === 'GET' && url.pathname.startsWith('/api/playback/availability/')) {
        const availLimit = availabilityRateLimiter.consume(extractClientKey(req));
        if (!availLimit.allowed) {
          return sendJson(res, 429, {
            error: 'Too many playback availability requests. Please slow down.',
            retryAfterSec: availLimit.retryAfterSec
          }, { ...corsHeaders, 'Retry-After': String(availLimit.retryAfterSec) });
        }
        const mediaId = decodeURIComponent(url.pathname.slice('/api/playback/availability/'.length));
        if (!mediaId) return sendJson(res, 400, { error: 'mediaId is required.' }, corsHeaders);
        const result = await playbackEngine.checkAvailability({
          mediaId,
          title: url.searchParams.get('title') || '',
          originalTitle: url.searchParams.get('originalTitle') || '',
          releaseYear: url.searchParams.get('releaseYear') || '',
          releaseDate: url.searchParams.get('releaseDate') || '',
          status: url.searchParams.get('status') || '',
          mediaType: url.searchParams.get('mediaType') || 'MOVIE',
          audioPreference: normalizeAudioPreference(url.searchParams.get('audio')),
          hints: extractHintsFromQuery(url.searchParams)
        });
        return sendJson(res, 200, playbackRelay.wrapOutcome(result, playbackRelay.resolveOrigin(req)), corsHeaders);
      }

      if (req.method === 'GET' && url.pathname.startsWith('/api/playback/sources/')) {
        let authenticatedUid = '';
        if (requirePlaybackAuth) {
          if (!fb.auth) {
            // Never fall back to unauthenticated stateless source resolution when REQUIRE_PLAYBACK_AUTH=true.
            return sendJson(res, 503, {
              status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
              error: 'Firebase Auth is not initialized on this server; playback source resolution requires valid Firebase Admin authentication.'
            }, corsHeaders);
          }
          const user = await verifyAuthenticatedBearer(req);
          if (!user) {
            return sendJson(res, 401, {
              status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
              error: 'Valid Firebase ID token is required for playback source resolution.'
            }, corsHeaders);
          }
          authenticatedUid = user.uid || '';
        }

        const sourceLimit = sourcesRateLimiter.consume(extractClientKey(req, authenticatedUid));
        if (!sourceLimit.allowed) {
          return sendJson(res, 429, {
            error: 'Too many playback source resolution requests. Please wait before retrying.',
            retryAfterSec: sourceLimit.retryAfterSec
          }, { ...corsHeaders, 'Retry-After': String(sourceLimit.retryAfterSec) });
        }

        const mediaId = decodeURIComponent(url.pathname.slice('/api/playback/sources/'.length));
        if (!mediaId) return sendJson(res, 400, { error: 'mediaId is required.' }, corsHeaders);
        const season = Math.max(0, Number(url.searchParams.get('season') || 0));
        const episode = Math.max(0, Number(url.searchParams.get('episode') || 0));
        const audioPreference = normalizeAudioPreference(url.searchParams.get('audio'));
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
        return sendJson(res, statusCode, playbackRelay.wrapOutcome(outcome, playbackRelay.resolveOrigin(req)), corsHeaders);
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
          }, corsHeaders);
        }
        const filteredSeasons = seasonFilter > 0
          ? data.seasons.filter((s) => Number(s.seasonNumber) === seasonFilter)
          : data.seasons;
        return sendJson(res, 200, {
          mediaId,
          provider: data.provider,
          seasons: filteredSeasons
        }, corsHeaders);
      }

      if (req.method === 'GET' && url.pathname.startsWith('/api/playback/episodes/')) {
        const mediaId = decodeURIComponent(url.pathname.slice('/api/playback/episodes/'.length));
        const mediaType = (url.searchParams.get('mediaType') || 'SERIES').toUpperCase();
        const data = await playbackEngine.getSeriesSeasonsAndEpisodes({
          mediaId,
          mediaType,
          hints: extractHintsFromQuery(url.searchParams)
        });
        return sendJson(res, 200, data, corsHeaders);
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
        }, corsHeaders);
      }

      if (req.method === 'POST' && url.pathname === '/api/playback/progress') {
        if (!fb.db || !fb.auth) {
          return sendJson(res, 503, { error: 'Firebase Admin is not configured on this server instance.' }, corsHeaders);
        }
        const user = await verifyAuthenticatedBearer(req);
        if (!user) return sendJson(res, 401, { error: 'Firebase ID token required.' }, corsHeaders);
        const body = await readJsonBody(req);
        const safeMediaId = String(body.mediaId || '').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 128);
        if (!safeMediaId) return sendJson(res, 400, { error: 'mediaId is required.' }, corsHeaders);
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
        return sendJson(res, 200, { ok: true, id: docId, completed }, corsHeaders);
      }

      if (req.method === 'POST' && url.pathname === '/sync/trigger') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable without Firestore credentials.' }, corsHeaders);
        const owner = await verifyOwnerBearer(req);
        if (!owner) return sendJson(res, 403, { error: 'Owner Firebase ID token required.' }, corsHeaders);
        const body = await readJsonBody(req);
        const result = await ingestor.runBatch({
          provider: String(body.provider || 'ANILIST').toUpperCase(),
          category: String(body.category || 'ANIME').toUpperCase(),
          maxPages: Number(body.maxPages || 3),
          resume: body.resume !== false,
          triggeredByUid: owner.uid
        });
        return sendJson(res, 200, result, corsHeaders);
      }

      if (req.method === 'POST' && url.pathname === '/sync/pause') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable.' }, corsHeaders);
        const owner = await verifyOwnerBearer(req);
        if (!owner) return sendJson(res, 403, { error: 'Owner Firebase ID token required.' }, corsHeaders);
        return sendJson(res, 200, { status: 'pausing', control: ingestor.requestPause() }, corsHeaders);
      }

      if (req.method === 'POST' && url.pathname === '/sync/cancel') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable.' }, corsHeaders);
        const owner = await verifyOwnerBearer(req);
        if (!owner) return sendJson(res, 403, { error: 'Owner Firebase ID token required.' }, corsHeaders);
        return sendJson(res, 200, { status: 'cancelling', control: ingestor.requestCancel() }, corsHeaders);
      }

      if (req.method === 'POST' && url.pathname === '/sync/scheduled') {
        if (!ingestor) return sendJson(res, 503, { error: 'Ingestion worker unavailable.' }, corsHeaders);
        if (!verifySchedulerSecret(req)) return sendJson(res, 403, { error: 'Invalid scheduler secret.' }, corsHeaders);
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
        return sendJson(res, 200, { results }, corsHeaders);
      }

      return sendJson(res, 404, { error: 'Not found' }, corsHeaders);
    } catch (err) {
      const status = Number(err?.statusCode) || 500;
      return sendJson(res, status, { error: err?.message || 'Internal server error' });
    }
  }

  return {
    handler,
    server: http.createServer(handler),
    playbackEngine,
    healthMonitor,
    sourceVerifier,
    providers,
    idMatcher,
    metadataEnrichment,
    catalogueService,
    personalMediaService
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

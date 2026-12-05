#!/usr/bin/env node
/**
 * Catalogue-wide playback smoke harness.
 *
 * Runs the known-bad regression titles (and any extra cases you pass) against a
 * running ingestion worker and asserts that each one resolves at least one
 * playable source. This is deliberately dependency-free so it can run on the
 * EC2 host, in CI, or from a laptop against the Cloudflare tunnel.
 *
 * Usage:
 *   node scripts/playback-smoke.mjs --base https://host [--token <firebase-id-token>]
 *   node scripts/playback-smoke.mjs --base http://localhost:8080 --availability
 *   CINEVAULT_BASE_URL=... CINEVAULT_FIREBASE_TOKEN=... npm run smoke:playback
 *
 * The `/api/playback/sources/:id` endpoint requires Firebase auth on production,
 * so pass `--token` (or CINEVAULT_FIREBASE_TOKEN) for a real end-to-end check.
 * Without a token the script falls back to the unauthenticated availability
 * endpoint, which still proves the provider pipeline returns a playable result.
 */

import { readFile } from 'node:fs/promises';

const DEFAULT_CASES = [
  {
    name: 'Venom (2018) — dead magnets must not win',
    id: 'tmdb_movie_335983',
    mediaType: 'MOVIE',
    title: 'Venom',
    releaseYear: '2018',
    audio: 'hi',
    minSources: 1
  },
  {
    name: 'Panchayat S05E02 — first source hangs',
    id: 'tmdb_series_101352',
    mediaType: 'SERIES',
    season: 5,
    episode: 2,
    title: 'Panchayat',
    releaseYear: '2025',
    audio: 'hi',
    minSources: 1
  },
  {
    name: 'Black Clover Season 2 (2026) — currently airing',
    id: 'anilist_anime_195604',
    mediaType: 'ANIME',
    season: 1,
    episode: 1,
    title: 'Black Clover Season 2',
    originalTitle: 'Black Clover 2nd Season',
    releaseYear: '2026',
    audio: 'sub',
    minSources: 1
  },
  {
    name: '3 Idiots — old classic, Hindi',
    id: 'tmdb_movie_20453',
    mediaType: 'MOVIE',
    title: '3 Idiots',
    releaseYear: '2009',
    audio: 'hi',
    minSources: 1
  },
  {
    name: 'Casablanca — 1943 classic, English',
    id: 'tmdb_movie_289',
    mediaType: 'MOVIE',
    title: 'Casablanca',
    releaseYear: '1943',
    audio: 'en',
    minSources: 1
  },
  {
    name: 'Mirzapur S01E01 — dual audio series',
    id: 'tmdb_series_84105',
    mediaType: 'SERIES',
    season: 1,
    episode: 1,
    title: 'Mirzapur',
    releaseYear: '2018',
    audio: 'hi',
    minSources: 1
  },
  {
    name: 'Overgeared — anime batch fallback',
    id: 'anilist_anime_212888',
    mediaType: 'ANIME',
    season: 1,
    episode: 1,
    title: 'Overgeared',
    originalTitle: 'Tempal: Item no Chikara',
    releaseYear: '2026',
    audio: 'sub',
    minSources: 1
  }
];

function parseArgs(argv) {
  const args = { base: process.env.CINEVAULT_BASE_URL || 'http://localhost:8080' };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--base') args.base = argv[++i];
    else if (arg === '--token') args.token = argv[++i];
    else if (arg === '--audio') args.audio = argv[++i];
    else if (arg === '--cases') args.cases = argv[++i];
    else if (arg === '--availability') args.availability = true;
    else if (arg === '--timeout') args.timeout = Number(argv[++i]);
    else if (arg === '--help' || arg === '-h') args.help = true;
  }
  args.base = String(args.base || '').trim().replace(/\/+$/, '');
  args.token = args.token || process.env.CINEVAULT_FIREBASE_TOKEN || '';
  args.timeout = Math.max(5_000, Number(args.timeout) || 90_000);
  return args;
}

async function loadCases(path) {
  if (!path) return DEFAULT_CASES;
  const raw = await readFile(path, 'utf8');
  const parsed = JSON.parse(raw);
  const cases = Array.isArray(parsed) ? parsed : parsed.cases;
  if (!Array.isArray(cases) || cases.length === 0) {
    throw new Error(`No cases found in ${path}`);
  }
  return cases;
}

function buildUrl(args, testCase) {
  const mode = args.availability && !args.token ? 'availability' : 'sources';
  const url = new URL(`${args.base}/api/playback/${mode}/${encodeURIComponent(testCase.id)}`);
  const params = url.searchParams;
  params.set('mediaType', String(testCase.mediaType || 'MOVIE'));
  if (testCase.season) params.set('season', String(testCase.season));
  if (testCase.episode) params.set('episode', String(testCase.episode));
  if (testCase.title) params.set('title', testCase.title);
  if (testCase.originalTitle) params.set('originalTitle', testCase.originalTitle);
  if (testCase.releaseYear) params.set('releaseYear', String(testCase.releaseYear));
  if (testCase.audio || args.audio) params.set('audio', testCase.audio || args.audio);
  for (const [key, value] of Object.entries(testCase.hints || {})) {
    if (value !== undefined && value !== null && value !== '') params.set(key, String(value));
  }
  return { url: url.toString(), mode };
}

async function fetchJson(url, token, timeoutMs) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  const startedAt = Date.now();
  try {
    const response = await fetch(url, {
      headers: token ? { Authorization: `Bearer ${token}` } : {},
      signal: controller.signal
    });
    const text = await response.text();
    let body = null;
    try { body = text ? JSON.parse(text) : null; } catch { body = { raw: text.slice(0, 300) }; }
    return { status: response.status, body, latencyMs: Date.now() - startedAt };
  } catch (err) {
    return {
      status: 0,
      body: { error: err?.name === 'AbortError' ? 'request timed out' : (err?.message || String(err)) },
      latencyMs: Date.now() - startedAt
    };
  } finally {
    clearTimeout(timer);
  }
}

function evaluate(testCase, result) {
  const problems = [];
  const body = result.body || {};
  const status = String(body.status || '').toUpperCase();
  const sources = Array.isArray(body.sources) ? body.sources : [];
  const playable = sources.filter((source) => {
    const format = String(source.format || '').toUpperCase();
    const uri = String(source.uri || source.url || '');
    return uri && format !== 'UNSUPPORTED';
  });

  if (result.status < 200 || result.status >= 300) {
    problems.push(`HTTP ${result.status}${body.error ? `: ${body.error}` : ''}`);
  }
  if (status && status !== 'AVAILABLE') {
    problems.push(`status=${status}${body.message ? ` (${body.message})` : ''}`);
  }
  if (playable.length < (testCase.minSources || 1)) {
    problems.push(`only ${playable.length} playable source(s)`);
  }
  if (testCase.requireRequestedAudio && body.requestedAudioAvailable === false) {
    problems.push(`requested audio ${body.requestedAudio || testCase.audio} unavailable`);
  }
  if (testCase.expectVerified && playable.every((source) => source.verified === false)) {
    problems.push('every torrent source failed verification');
  }

  return {
    ok: problems.length === 0,
    problems,
    status,
    sources: playable,
    requestedAudio: body.requestedAudio || '',
    requestedAudioAvailable: body.requestedAudioAvailable,
    message: body.message || body.error || ''
  };
}

function describeSource(source) {
  const audio = source.audioLanguage || source.language || 'Original';
  const quality = source.quality || source.qualityLabel || '?';
  const provider = source.provider || source.providerName || '';
  const verified = source.verified === true ? 'verified' : source.verified === false ? 'dead' : 'unprobed';
  return `${quality} ${audio} [${provider || 'unknown'}] ${verified}`;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    console.log('Usage: node scripts/playback-smoke.mjs --base <url> [--token <firebase-id-token>] [--cases cases.json] [--availability]');
    return;
  }
  if (!args.base) throw new Error('--base (or CINEVAULT_BASE_URL) is required');

  const cases = await loadCases(args.cases);
  console.log(`Playback smoke: ${cases.length} case(s) against ${args.base}`);
  console.log(args.token ? 'Mode: authenticated /api/playback/sources' : 'Mode: unauthenticated /api/playback/availability');
  console.log('');

  let failures = 0;
  for (const testCase of cases) {
    const { url, mode } = buildUrl(args, testCase);
    const result = await fetchJson(url, args.token, args.timeout);
    const outcome = evaluate(testCase, result);
    const marker = outcome.ok ? 'PASS' : 'FAIL';
    const seconds = (result.latencyMs / 1000).toFixed(1);
    console.log(`${marker}  ${testCase.name || testCase.id}  (${seconds}s, ${mode})`);
    if (outcome.sources.length > 0) {
      for (const source of outcome.sources.slice(0, 4)) {
        console.log(`        - ${describeSource(source)}`);
      }
    }
    if (!outcome.ok) {
      failures += 1;
      for (const problem of outcome.problems) console.log(`        ! ${problem}`);
    }
    console.log('');
  }

  if (failures > 0) {
    console.error(`${failures}/${cases.length} case(s) failed`);
    process.exitCode = 1;
    return;
  }
  console.log(`All ${cases.length} case(s) passed`);
}

main().catch((err) => {
  console.error(`playback-smoke failed: ${err?.message || err}`);
  process.exitCode = 1;
});

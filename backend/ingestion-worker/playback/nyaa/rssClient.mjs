/**
 * Nyaa.si RSS client.
 *
 * Nyaa is the upstream index behind Shana Project and most anime torrent
 * aggregators. Its RSS feed is public, needs no HTML scraping, and exposes the
 * per-release info hash, size, seeders and category — everything the torrent
 * bridge needs to build a magnet without downloading the `.torrent` file.
 *
 * This module is dependency-free and side-effect free (apart from the explicit
 * `fetchSearchFeed` call) so the parser can be unit tested with plain XML.
 */

export const DEFAULT_NYAA_BASE_URL = 'https://nyaa.si';

const TRACKERS = Object.freeze([
  'udp://tracker.opentrackr.org:1337/announce',
  'udp://open.stealth.si:80/announce',
  'udp://tracker.torrent.eu.org:451/announce',
  'udp://exodus.desync.com:6969/announce'
]);

export function decodeHtmlEntities(value = '') {
  return String(value)
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#0?39;/g, "'")
    .replace(/&apos;/g, "'")
    .replace(/&#x([0-9a-f]+);/gi, (_m, hex) => String.fromCodePoint(parseInt(hex, 16)))
    .replace(/&#(\d+);/g, (_m, dec) => String.fromCodePoint(parseInt(dec, 10)));
}

function stripCdata(value = '') {
  const raw = String(value).trim();
  const match = raw.match(/^<!\[CDATA\[([\s\S]*)\]\]>$/);
  return match ? match[1] : raw;
}

function firstTag(xml, tag) {
  const re = new RegExp(`<${tag}(?:\\s[^>]*)?>([\\s\\S]*?)</${tag}>`, 'i');
  const match = String(xml || '').match(re);
  return match ? stripCdata(match[1]) : '';
}

function parseSizeToBytes(label = '') {
  const text = String(label).trim().replace(/,/g, '');
  const match = text.match(/([\d.]+)\s*(B|KiB|MiB|GiB|TiB|KB|MB|GB|TB)/i);
  if (!match) return 0;
  const value = Number(match[1]);
  const unit = match[2].toLowerCase();
  const multiplier = {
    b: 1,
    kib: 1024,
    mib: 1024 ** 2,
    gib: 1024 ** 3,
    tib: 1024 ** 4,
    kb: 1000,
    mb: 1000 ** 2,
    gb: 1000 ** 3,
    tb: 1000 ** 4
  }[unit] || 1;
  return Math.round(value * multiplier);
}

/** Build a magnet from an info hash + display name + public trackers. */
export function buildMagnet({ infoHash = '', title = '' } = {}) {
  const hash = String(infoHash || '').trim().toLowerCase();
  if (!/^[a-f0-9]{32,40}$/.test(hash)) return '';
  // BitTorrent v2 hashes are 64 hex chars; WebTorrent understands v1 btih.
  if (hash.length !== 40 && hash.length !== 32) return '';
  // Build the magnet by hand: URLSearchParams escapes the `urn:btih:` prefix
  // (`urn%3Abtih%3A`), which some clients refuse even though it is technically
  // valid. Every torrent client emits the unescaped form.
  const parts = [`xt=urn:btih:${hash}`];
  if (title) parts.push(`dn=${encodeURIComponent(title)}`);
  for (const tracker of TRACKERS) parts.push(`tr=${encodeURIComponent(tracker)}`);
  return `magnet:?${parts.join('&')}`;
}

/** Parse one Nyaa RSS `<item>` into a normalized release descriptor. */
export function parseNyaaItem(itemXml = '') {
  const title = decodeHtmlEntities(firstTag(itemXml, 'title')).trim();
  const link = decodeHtmlEntities(firstTag(itemXml, 'link')).trim();
  const guid = decodeHtmlEntities(firstTag(itemXml, 'guid')).trim();
  const pubDate = decodeHtmlEntities(firstTag(itemXml, 'pubDate')).trim();
  if (!title) return null;

  const infoHash = decodeHtmlEntities(firstTag(itemXml, 'nyaa:infoHash')).trim();
  const sizeLabel = decodeHtmlEntities(firstTag(itemXml, 'nyaa:size')).trim();
  const seeders = Number(firstTag(itemXml, 'nyaa:seeders')) || 0;
  const leechers = Number(firstTag(itemXml, 'nyaa:leechers')) || 0;
  const downloads = Number(firstTag(itemXml, 'nyaa:downloads')) || 0;
  const category = decodeHtmlEntities(firstTag(itemXml, 'nyaa:category')).trim();
  const trusted = /yes/i.test(firstTag(itemXml, 'nyaa:trusted'));

  return {
    title,
    link,
    guid: guid || link,
    pubDate,
    sizeLabel,
    sizeBytes: parseSizeToBytes(sizeLabel),
    seeders,
    leechers,
    downloads,
    category,
    trusted,
    infoHash,
    magnet: buildMagnet({ infoHash, title }),
    torrentUrl: link
  };
}

export function parseNyaaFeed(xml = '') {
  const items = [];
  const re = /<item(?:\s[^>]*)?>([\s\S]*?)<\/item>/gi;
  let match;
  while ((match = re.exec(String(xml)))) {
    const parsed = parseNyaaItem(match[1]);
    if (parsed) items.push(parsed);
  }
  return items;
}

/**
 * Fetch and parse a Nyaa search RSS feed.
 *
 * @param {object} options
 * @param {string} options.query
 * @param {string} [options.baseUrl]
 * @param {string} [options.category] Nyaa category filter, defaults to 1_2.
 * @param {number} [options.timeoutMs]
 * @param {Function} [options.fetchImpl]
 */
export async function fetchSearchFeed({
  query,
  baseUrl = DEFAULT_NYAA_BASE_URL,
  category = '1_2',
  timeoutMs = 10000,
  fetchImpl = fetch
} = {}) {
  const clean = String(query || '').trim();
  if (!clean) return [];

  const base = String(baseUrl || DEFAULT_NYAA_BASE_URL).trim().replace(/\/+$/, '');
  const params = new URLSearchParams({ page: 'rss', q: clean, c: category, f: '0' });
  const url = `${base}/?${params.toString()}`;

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.max(1000, Number(timeoutMs) || 10000));
  try {
    const resp = await fetchImpl(url, {
      method: 'GET',
      headers: {
        Accept: 'application/rss+xml, application/xml, text/xml',
        'User-Agent': 'CineVault/1.0 (+https://github.com/Aditya-git4/CineVault)'
      },
      signal: controller.signal
    });
    if (!resp.ok) {
      const err = new Error(`Nyaa feed returned HTTP ${resp.status}`);
      err.status = resp.status;
      throw err;
    }
    return parseNyaaFeed(await resp.text());
  } finally {
    clearTimeout(timer);
  }
}

export { TRACKERS, parseSizeToBytes };

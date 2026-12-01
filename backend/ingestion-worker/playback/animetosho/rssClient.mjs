/**
 * AnimeTosho RSS client.
 *
 * AnimeTosho exposes no JSON API (`/api` is 410 Gone), but it does expose
 * machine-friendly RSS/Atom feeds at feed.animetosho.net. The RSS `<description>`
 * already contains the real per-release download links (Torrent, Magnet, NZB and
 * the free DDL mirrors AkiraBox / BuzzHeavier / GoFile / MultiUp), so a single
 * feed request is enough to discover both the release metadata and its mirrors.
 *
 * This module is intentionally dependency-free and side-effect free (apart from
 * the explicit `fetchSearchFeed` call) so it can be unit tested with plain XML.
 */

export const DEFAULT_FEED_BASE_URL = 'https://feed.animetosho.net';

const DDL_HOSTS = Object.freeze({
  akirabox: 'AkiraBox',
  buzzheavier: 'BuzzHeavier',
  gofile: 'GoFile',
  multiup: 'MultiUp'
});

export function decodeHtmlEntities(value = '') {
  return String(value)
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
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

/**
 * Extract every anchor in an HTML fragment as { href, text }.
 * The RSS description is small and well-formed, so a targeted regex is safe.
 */
function extractAnchors(html = '') {
  const anchors = [];
  const re = /<a\s+[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi;
  let match;
  while ((match = re.exec(String(html)))) {
    anchors.push({
      href: decodeHtmlEntities(match[1]).trim(),
      text: decodeHtmlEntities(match[2]).replace(/<[^>]+>/g, '').trim()
    });
  }
  return anchors;
}

function hostKeyFromUrl(url = '') {
  const lower = String(url).toLowerCase();
  if (lower.includes('akirabox.')) return 'akirabox';
  if (lower.includes('buzzheavier.')) return 'buzzheavier';
  if (lower.includes('gofile.')) return 'gofile';
  if (lower.includes('multiup.')) return 'multiup';
  return '';
}

/**
 * Parse one RSS `<item>` into a normalized release descriptor.
 *
 * @param {string} itemXml raw `<item>...</item>` inner XML
 * @returns {object|null}
 */
export function parseRssItem(itemXml = '') {
  const title = decodeHtmlEntities(firstTag(itemXml, 'title')).trim();
  const link = decodeHtmlEntities(firstTag(itemXml, 'link')).trim();
  const guid = decodeHtmlEntities(firstTag(itemXml, 'guid')).trim();
  const pubDate = decodeHtmlEntities(firstTag(itemXml, 'pubDate')).trim();
  if (!title) return null;

  // Descriptions are usually CDATA-wrapped HTML, but some feeds double-escape
  // the markup; decode once so both shapes yield real anchors.
  const description = decodeHtmlEntities(stripCdata(firstTag(itemXml, 'description')));
  const anchors = extractAnchors(description);

  let sizeLabel = '';
  const sizeMatch = description.match(/Total Size:\s*([^<]+)/i);
  if (sizeMatch) sizeLabel = decodeHtmlEntities(sizeMatch[1]).trim();

  const ddl = {};
  let magnet = '';
  let torrentUrl = '';
  let nzbUrl = '';

  for (const anchor of anchors) {
    const label = anchor.text.toLowerCase();
    if (label === 'torrent') torrentUrl = anchor.href;
    else if (label === 'magnet') magnet = anchor.href;
    else if (label === 'nzb') nzbUrl = anchor.href;
    else {
      const hostKey = hostKeyFromUrl(anchor.href);
      if (hostKey && !ddl[hostKey]) {
        ddl[hostKey] = { host: hostKey, label: DDL_HOSTS[hostKey], url: anchor.href };
      }
    }
  }

  return {
    title,
    link,
    guid: guid || link,
    pubDate,
    sizeLabel,
    sizeBytes: parseSizeToBytes(sizeLabel),
    description,
    magnet,
    torrentUrl,
    nzbUrl,
    ddl,
    ddlHosts: Object.keys(ddl)
  };
}

/**
 * Parse a full RSS document into release descriptors.
 *
 * @param {string} xml
 * @returns {object[]}
 */
export function parseRssFeed(xml = '') {
  const items = [];
  const re = /<item(?:\s[^>]*)?>([\s\S]*?)<\/item>/gi;
  let match;
  while ((match = re.exec(String(xml)))) {
    const parsed = parseRssItem(match[1]);
    if (parsed) items.push(parsed);
  }
  return items;
}

/**
 * Fetch and parse the AnimeTosho search feed for a query.
 *
 * @param {object} options
 * @param {string} options.query
 * @param {string} [options.feedBaseUrl]
 * @param {number} [options.timeoutMs]
 * @param {Function} [options.fetchImpl]
 * @returns {Promise<object[]>}
 */
export async function fetchSearchFeed({
  query,
  feedBaseUrl = DEFAULT_FEED_BASE_URL,
  timeoutMs = 12000,
  fetchImpl = fetch
} = {}) {
  const clean = String(query || '').trim();
  if (!clean) return [];

  const base = String(feedBaseUrl || DEFAULT_FEED_BASE_URL).trim().replace(/\/+$/, '');
  const url = `${base}/rss2?${new URLSearchParams({ q: clean }).toString()}`;

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.max(1000, Number(timeoutMs) || 12000));
  try {
    const resp = await fetchImpl(url, {
      method: 'GET',
      headers: { Accept: 'application/rss+xml, application/xml, text/xml' },
      signal: controller.signal
    });
    if (!resp.ok) {
      const err = new Error(`AnimeTosho feed returned HTTP ${resp.status}`);
      err.status = resp.status;
      throw err;
    }
    const xml = await resp.text();
    return parseRssFeed(xml);
  } finally {
    clearTimeout(timer);
  }
}

export { DDL_HOSTS, parseSizeToBytes, extractAnchors };

/**
 * AnimeTosho release title parser + scorer.
 *
 * Release names are the only structured metadata AnimeTosho gives us, e.g.:
 *   [Yameii] Frieren - Beyond Journey's End - S02E10 [English Dub] [CR WEB-DL 1080p H264 AAC]
 *   [SubsPlease] Sousou no Frieren S2 (01-10) (1080p) [Batch]
 *   BLEACH.Thousand.Year.Blood.War.S04E10.DEATH.and.STRAWBERRY.1080p.HULU.WEB-DL.DUB.AAC2.0.H.264 [English Dub]
 *
 * We parse season/episode/audio/quality/codec, then rank candidates for a
 * requested (title, season, episode, audio) tuple.
 */

function normalizeText(value = '') {
  return String(value)
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
}

function diceSimilarity(a, b) {
  if (!a || !b) return 0;
  if (a === b) return 1;
  if (a.length < 2 || b.length < 2) return 0;
  const bigrams = new Map();
  for (let i = 0; i < a.length - 1; i++) {
    const bg = a.slice(i, i + 2);
    bigrams.set(bg, (bigrams.get(bg) || 0) + 1);
  }
  let overlap = 0;
  for (let i = 0; i < b.length - 1; i++) {
    const bg = b.slice(i, i + 2);
    const count = bigrams.get(bg) || 0;
    if (count > 0) {
      overlap += 1;
      bigrams.set(bg, count - 1);
    }
  }
  return (2 * overlap) / (a.length + b.length - 2);
}

/** Remove group prefixes / bracketed tags so titles compare cleanly. */
export function cleanReleaseTitle(title = '') {
  return String(title)
    .replace(/^\s*\[[^\]]+\]\s*/, '')
    .replace(/\[[^\]]*\]/g, ' ')
    .replace(/\([^)]*\)/g, ' ')
    .replace(/[._]+/g, ' ')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/**
 * Reduce a release name to just the series title by cutting everything from
 * the first episode/season marker, quality tag or release-group suffix.
 *
 *   "Frieren - Beyond Journey's End - S02E10 1080p H264" -> "Frieren - Beyond Journey's End"
 *   "[SubsPlease] Sousou no Frieren S2 (01-10) [Batch]"   -> "Sousou no Frieren"
 */
export function extractSeriesTitle(title = '') {
  const cleaned = cleanReleaseTitle(title);
  const cutPatterns = [
    /\bS\d{1,2}\s*E(?:P)?\s*\d{1,4}\b/i,
    /\bS\d{1,2}\s*[-_. ]\s*\d{1,4}\b/i,
    /\bS\d{1,2}\b/i,
    /\bSeason\s*\d{1,2}\b/i,
    /\b\d{1,2}(?:st|nd|rd|th)\s*Season\b/i,
    /\bE(?:P)?\s*\d{1,4}\b/i,
    /\bEpisode\s*\d{1,4}\b/i,
    /\b(?:Batch|Complete|Season\s+Pack)\b/i,
    /\s[-–—]\s*\d{1,4}(?=\s*(?:[\[(]|$))/,
    /\b(?:2160p|1080p|720p|480p|4K|UHD|FHD|HEVC|AV1|H\.?26[45]|WEB-?DL|WEBRip|BluRay|BDRip|DVDRip|Dual\s*Audio)\b/i
  ];

  let result = cleaned;
  for (const pattern of cutPatterns) {
    const match = result.match(pattern);
    if (match && match.index > 0) {
      result = result.slice(0, match.index);
    }
  }
  return result
    .replace(/[-–—:,\s]+$/, '')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/** Classify the audio carried by a release. */
export function parseAudio(title = '') {
  const text = String(title);
  const hasDub = /\benglish\s*dub\b|\bdub(bed)?\b|\bdub\s*only\b/i.test(text);
  // "Multi-Subs" describes subtitles, not audio, so do not treat it as dub.
  const hasMulti = /\bdual[\s-]?audio\b|\bmulti[\s-]?audio\b|\bmuti\b|\bdub\s*&\s*sub\b|\bmulti\b(?![\s-]*sub)/i.test(text);
  if (hasMulti) {
    return { audioKind: 'multi', audioLabel: 'Dual Audio (Dub + Sub)' };
  }
  if (hasDub) {
    return { audioKind: 'dub', audioLabel: 'English Dub' };
  }
  return { audioKind: 'sub', audioLabel: 'Japanese (Sub)' };
}

/** Parse quality + codec hints from the release name. */
export function parseQuality(title = '') {
  const text = String(title);
  let quality = 'Auto';
  let heightPx = 0;
  if (/2160p|4k|uhd/i.test(text)) { quality = '4K'; heightPx = 2160; }
  else if (/1080p|fhd/i.test(text)) { quality = '1080p'; heightPx = 1080; }
  else if (/720p|hd/i.test(text)) { quality = '720p'; heightPx = 720; }
  else if (/480p|sd/i.test(text)) { quality = '480p'; heightPx = 480; }

  let codec = '';
  if (/\bhevc\b|\bx265\b|\bh\.?265\b/i.test(text)) codec = 'HEVC';
  else if (/\bav1\b/i.test(text)) codec = 'AV1';
  else if (/\bvp9\b/i.test(text)) codec = 'VP9';
  else if (/\bx264\b|\bh\.?264\b|\bavc\b/i.test(text)) codec = 'H.264';

  return { quality, heightPx, codec };
}

/**
 * Parse season/episode from a release name.
 * Returns { season, episode, isBatch } where 0 means "not specified".
 */
export function parseEpisode(title = '') {
  const text = String(title);

  // Episode ranges: "S01E41-E50", "S2 01-10", "(01-10)", "01~12".
  const seRange = text.match(/\bS(\d{1,2})\s*E(?:P)?\s*(\d{1,4})\s*[-~]\s*E?(?:P)?\s*(\d{1,4})\b/i);
  const sDashRange = text.match(/\bS(\d{1,2})\s*[-_. ]\s*(\d{1,4})\s*[-~]\s*(\d{1,4})\b/i);
  const bracketRange = text.match(/[\[(]\s*(\d{1,4})\s*[-~]\s*(\d{1,4})\s*[\])]/);
  const isBatchWord = /\b(batch|complete|season\s+pack)\b/i.test(text);

  // Multi-season packs: "Seasons 1-4", "S01-S04", "Season 1 to 4". These are
  // dangerous for a single-episode request because the pack may belong to a
  // different entry in the franchise (e.g. the 2017 Black Clover batch being
  // served for the 2026 "Black Clover Season 2").
  const seasonRange = text.match(/\bSeasons?\s*(\d{1,2})\s*(?:[-–~]|to)\s*(\d{1,2})\b/i)
    || text.match(/\bS(\d{1,2})\s*[-–~]\s*S(\d{1,2})\b/i);
  const seasonRangeStart = seasonRange ? Number(seasonRange[1]) || 0 : 0;
  const seasonRangeEnd = seasonRange ? Number(seasonRange[2]) || 0 : 0;
  const pluralSeasons = /\bSeasons\s+\d|\bSeasons\s*:/i.test(text);
  const isMultiSeason = Boolean(
    (seasonRangeStart > 0 && seasonRangeEnd > seasonRangeStart) ||
    pluralSeasons
  );

  // Bare ranges are extremely common in batch names and carry no S/E marker:
  //   "[Raze] Overgeared - 01-10 (Dual-Audio)"  -> episodes 1..10
  // Capture them before the generic matcher below grabs the last number (10).
  const bareRangeMatch = text.match(/(?:^|[\s\-–—(])(\d{1,4})\s*[-~–—]\s*(\d{1,4})(?=\s|$|[\[(])/);
  let bareRange = null;
  if (bareRangeMatch) {
    const start = Number(bareRangeMatch[1]) || 0;
    const end = Number(bareRangeMatch[2]) || 0;
    // Ignore year spans ("2020-2024") and resolution-like values.
    const looksLikeYear = start >= 1900 && start <= 2099 && end >= 1900 && end <= 2099;
    const looksLikeResolution = /^(?:2160|1080|720|480|360)$/.test(bareRangeMatch[1]);
    if (end > start && !looksLikeYear && !looksLikeResolution) {
      bareRange = bareRangeMatch;
    }
  }

  let season = 0;
  const seasonExplicit = text.match(/\bS(\d{1,2})\b/i)
    || text.match(/\bSeason\s*(\d{1,2})\b/i)
    || text.match(/\b(\d{1,2})(?:st|nd|rd|th)\s*Season\b/i);
  if (seasonExplicit) season = Number(seasonExplicit[1]) || 0;

  let episode = 0;
  let episodeStart = 0;
  let episodeEnd = 0;

  if (seRange) {
    season = Number(seRange[1]) || season;
    episodeStart = Number(seRange[2]) || 0;
    episodeEnd = Number(seRange[3]) || 0;
    episode = episodeStart;
  } else if (sDashRange) {
    season = Number(sDashRange[1]) || season;
    episodeStart = Number(sDashRange[2]) || 0;
    episodeEnd = Number(sDashRange[3]) || 0;
    episode = episodeStart;
  } else if (bareRange) {
    // "[Raze] Overgeared - 01-10 (Dual-Audio)" spans episodes 1..10; without
    // this branch the generic matcher below would read it as episode 10 only.
    episodeStart = Number(bareRange[1]) || 0;
    episodeEnd = Number(bareRange[2]) || 0;
    episode = episodeStart;
  } else {
    const se = text.match(/\bS(\d{1,2})\s*E(?:P)?\s*(\d{1,4})\b/i);
    if (se) {
      season = Number(se[1]) || season;
      episode = Number(se[2]) || 0;
    }
    if (!episode) {
      const sDash = text.match(/\bS(\d{1,2})\s*[-_. ]\s*(\d{1,4})\b/i);
      if (sDash && !/S\d{1,2}E/i.test(text)) {
        season = Number(sDash[1]) || season;
        episode = Number(sDash[2]) || 0;
      }
    }
    if (!episode) {
      const ep = text.match(/\bE(?:P)?\s*(\d{1,4})\b/i)
        || text.match(/\bEpisode\s*(\d{1,4})\b/i);
      if (ep) episode = Number(ep[1]) || 0;
    }
    if (!episode) {
      // "- 05", " - 105 ", trailing "[05]" / "(05)"
      const dashEp = text.match(/[-–]\s*(\d{1,4})(?=\s*(?:\[|\(|$|\s*[A-Za-z]))/);
      if (dashEp) episode = Number(dashEp[1]) || 0;
    }
    if (!episode) {
      const bracketEp = text.match(/[\[(]\s*(\d{1,4})\s*[\])]/);
      if (bracketEp && !bracketRange) episode = Number(bracketEp[1]) || 0;
    }
  }

  // Bare "(01-10)" / "01~12" ranges carry the episode span without S/E markers.
  if (!episodeStart && bracketRange) {
    episodeStart = Number(bracketRange[1]) || 0;
    episodeEnd = Number(bracketRange[2]) || 0;
    if (!episode) episode = episodeStart;
  }

  const isBatch = Boolean(
    seRange || sDashRange || bareRange || bracketRange || isBatchWord
    || (season > 0 && episode === 0 && /\bS\d{1,2}\b/i.test(text))
  );

  return {
    season,
    episode,
    episodeStart,
    episodeEnd,
    seasonStart: seasonRangeStart,
    seasonEnd: seasonRangeEnd,
    isMultiSeason,
    isBatch
  };
}

/**
 * Extract a release year such as "(2017)" or ".2026." without mistaking a
 * resolution (1920x1080) or a season number for a year.
 */
export function parseReleaseYear(title = '') {
  const text = String(title);
  // Do not treat an episode number ("S01E2026") or a resolution as a year.
  const matches = text.matchAll(/(?<![xXeE\d])(19\d{2}|20\d{2})(?!\d|[pPxX])/g);
  for (const match of matches) {
    const year = Number(match[1]);
    if (year >= 1900 && year <= 2099) return year;
  }
  return 0;
}

/**
 * Parse everything useful out of a release title.
 */
export function parseReleaseTitle(title = '') {
  const episode = parseEpisode(title);
  const audio = parseAudio(title);
  const quality = parseQuality(title);
  const seriesTitle = extractSeriesTitle(title);
  return {
    rawTitle: String(title),
    cleanTitle: cleanReleaseTitle(title),
    normalizedTitle: normalizeText(cleanReleaseTitle(title)),
    seriesTitle,
    normalizedSeriesTitle: normalizeText(seriesTitle),
    releaseYear: parseReleaseYear(title),
    ...episode,
    ...audio,
    ...quality
  };
}

/**
 * Score a release against the requested tuple. Higher is better.
 * Returns null when the release is clearly the wrong episode/season.
 */
export function scoreRelease(release, request = {}) {
  if (!release) return null;
  const wantEpisode = Number(request.episode || 0);
  const wantSeason = Number(request.season || 0);
  const absoluteEpisode = Number(request.absoluteEpisode || 0);
  const wantAudio = String(request.audioPreference || 'sub').toLowerCase() === 'dub' ? 'dub' : 'sub';

  const parsed = release.parsed || parseReleaseTitle(release.title);

  // A release that names a different year is a different entry in the
  // franchise. This is what stops the 2017 Black Clover batch from being used
  // for the 2026 "Black Clover Season 2".
  const wantYear = Number(request.releaseYear || 0);
  if (wantYear > 0 && Number(parsed.releaseYear) > 0 && Math.abs(wantYear - Number(parsed.releaseYear)) > 1) {
    return null;
  }

  // "Seasons 1-4" / "S01-S04" / "Complete Series" packs cannot be trusted to
  // map a single requested episode to the right season of a specific entry.
  if (wantEpisode > 0 && parsed.isMultiSeason) return null;

  if (wantEpisode > 0) {
    if (parsed.isBatch) {
      // A batch can contain the requested episode, but only if its range does.
      // Without a known range keep it as a weak fallback; with a range that
      // excludes the episode (e.g. "S01E41-E50" for episode 1) reject it.
      const start = Number(parsed.episodeStart) || Number(parsed.episode) || 0;
      const end = Number(parsed.episodeEnd) || start;
      if (start > 0 && end > 0 && (wantEpisode < start || wantEpisode > end)) {
        return null;
      }
    } else if (parsed.episode !== wantEpisode) {
      return null;
    }
  }
  if (wantSeason > 0 && parsed.season > 0 && parsed.season !== wantSeason) {
    // Long-runners are often encoded as "S01E1162" (season 1, absolute episode)
    // even though TMDB reports "S23E07". When the parsed episode is the known
    // absolute number for this request, accept it and ignore the season label.
    const absoluteMatch = absoluteEpisode > 0 && Number(parsed.episode) === absoluteEpisode;
    if (!absoluteMatch) return null;
  }

  const queryTitles = Array.isArray(request.titles) && request.titles.length > 0
    ? request.titles
    : [request.title];
  const queryNorms = queryTitles
    .map((value) => normalizeText(value || ''))
    .filter(Boolean);
  const releaseSeriesNorm = parsed.normalizedSeriesTitle || parsed.normalizedTitle || '';

  let titleSim = queryNorms.length === 0 || !releaseSeriesNorm ? 0.5 : 0;
  for (const queryNorm of queryNorms) {
    let sim = diceSimilarity(queryNorm, releaseSeriesNorm);
    // Feed search already filters by title, so accept a strong containment
    // match (e.g. "Frieren" vs "Sousou no Frieren") as well.
    if (releaseSeriesNorm.includes(queryNorm)) sim = Math.max(sim, 0.75);
    if (sim > titleSim) titleSim = sim;
  }

  // Only reject obvious mismatches.
  if (queryNorms.length > 0 && titleSim < 0.32) return null;

  let score = titleSim * 25;

  if (wantEpisode > 0 && parsed.episode === wantEpisode && !parsed.isBatch) score += 45;
  if (wantSeason > 0 && parsed.season === wantSeason) score += 10;
  if (parsed.isBatch) score -= 18;

  // Audio preference is the single most important signal.
  if (wantAudio === 'dub') {
    if (parsed.audioKind === 'dub') score += 60;
    else if (parsed.audioKind === 'multi') score += 45;
    else score -= 35;
  } else {
    if (parsed.audioKind === 'sub') score += 30;
    else if (parsed.audioKind === 'multi') score += 20;
    else score -= 20;
  }

  // Quality: prefer 1080p, then 720p, then 4K (size/compat), then 480p.
  if (parsed.quality === '1080p') score += 12;
  else if (parsed.quality === '720p') score += 7;
  else if (parsed.quality === '4K') score += 5;
  else if (parsed.quality === '480p') score += 1;

  // Compatibility: HEVC/AV1 can fail on some phones; prefer H.264 when close.
  if (parsed.codec === 'H.264') score += 4;
  else if (parsed.codec === 'HEVC' || parsed.codec === 'AV1') score -= 3;

  // Prefer releases that actually have a free DDL mirror.
  const ddlHosts = Array.isArray(release.ddlHosts) ? release.ddlHosts : [];
  if (ddlHosts.length > 0) score += 18;
  if (ddlHosts.includes('gofile')) score += 6;
  if (ddlHosts.includes('buzzheavier')) score += 4;
  if (ddlHosts.includes('akirabox')) score += 2;
  if (ddlHosts.includes('multiup')) score += 1;

  // A magnet/torrent fallback is better than nothing.
  if (release.magnet || release.torrentUrl) score += 2;

  return { release, parsed, score, titleSim };
}

/**
 * Rank releases for a request, best first.
 */
export function rankReleases(releases = [], request = {}, { limit = 6 } = {}) {
  const scored = [];
  for (const release of releases) {
    const result = scoreRelease(release, request);
    if (result) scored.push(result);
  }
  scored.sort((a, b) => b.score - a.score);
  return scored.slice(0, Math.max(1, Number(limit) || 6));
}

export { normalizeText, diceSimilarity };

import { FieldValue } from 'firebase-admin/firestore';
import { findBestMatch, mergeRecords, normalizeTitle, sanitizeId } from './matcher.mjs';
import { fetchAniListPage } from '../providers/anilist.mjs';
import { fetchTmdbPage } from '../providers/tmdb.mjs';
import { fetchMovieBoxHomePage } from '../providers/moviebox.mjs';

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function withRetry(fn, maxAttempts = 3, baseDelayMs = 500) {
  let delay = baseDelayMs;
  for (let attempt = 1; attempt <= maxAttempts; attempt++) {
    try {
      return await fn();
    } catch (err) {
      if (attempt === maxAttempts) throw err;
      const waitMs = Math.max(delay, Number(err?.retryAfterMs || 0));
      await sleep(Math.min(8000, waitMs));
      delay *= 2;
    }
  }
}

export class CatalogueIngestor {
  constructor(db) {
    this.db = db;
    this.activeControl = { running: false, pause: false, cancel: false, jobId: '' };
  }

  requestPause() {
    if (this.activeControl.running) this.activeControl.pause = true;
    return this.activeControl;
  }

  requestCancel() {
    if (this.activeControl.running) this.activeControl.cancel = true;
    return this.activeControl;
  }

  async runBatch({ provider = 'ANILIST', category = 'ANIME', maxPages = 3, resume = true, triggeredByUid = 'scheduler' }) {
    if (this.activeControl.running) {
      throw new Error(`Sync job ${this.activeControl.jobId} is already running.`);
    }

    const stateId = sanitizeId(`${provider.toLowerCase()}_${category.toLowerCase()}`, 'state');
    const stateRef = this.db.collection('ingestion_state').doc(stateId);
    const stateSnap = await stateRef.get();
    const existingState = stateSnap.exists ? stateSnap.data() : null;

    const startPage = resume && existingState ? Math.max(1, (existingState.lastCompletedPage || 0) + 1) : 1;
    const bounded = Math.max(1, Math.min(100, Number(maxPages) || 3));
    const endPage = Math.min(5000, startPage + bounded - 1);

    const jobId = sanitizeId(`job_${provider.toLowerCase()}_${category.toLowerCase()}_${Date.now()}`, 'job');
    const jobRef = this.db.collection('ingestion_jobs').doc(jobId);

    this.activeControl = { running: true, pause: false, cancel: false, jobId };

    let processed = 0;
    let inserted = 0;
    let updated = 0;
    let duplicates = 0;
    let errors = 0;
    let lastError = '';
    let lastCompletedPage = existingState?.lastCompletedPage || 0;
    let totalSynced = existingState?.totalSynced || 0;

    await jobRef.set({
      provider,
      category,
      status: 'RUNNING',
      currentPage: startPage,
      maxPages: endPage,
      processedCount: 0,
      insertedCount: 0,
      updatedCount: 0,
      duplicateCandidateCount: 0,
      errorCount: 0,
      lastError: '',
      triggeredByUid,
      createdAt: FieldValue.serverTimestamp(),
      updatedAt: FieldValue.serverTimestamp()
    });

    await this.writeLog(jobId, 'INFO', `Worker started ${provider}/${category} pages ${startPage}..${endPage}`, startPage);

    let finalStatus = 'COMPLETED';
    try {
      for (let page = startPage; page <= endPage; page++) {
        if (this.activeControl.cancel) {
          finalStatus = 'CANCELLED';
          await this.writeLog(jobId, 'WARN', `Cancelled before page ${page}`, page);
          break;
        }
        if (this.activeControl.pause) {
          finalStatus = 'PAUSED';
          await this.writeLog(jobId, 'INFO', `Paused cleanly before page ${page}`, page);
          break;
        }

        const paged = await withRetry(() => this.fetchPage(provider, category, page));
        if (!paged.items.length) {
          await this.writeLog(jobId, 'INFO', `No items returned at page ${page}; finishing.`, page);
          break;
        }

        // Controlled concurrency (4 at a time)
        for (let i = 0; i < paged.items.length; i += 4) {
          const slice = paged.items.slice(i, i + 4);
          const outcomes = await Promise.allSettled(slice.map((item) => this.upsertItem(item)));
          for (const out of outcomes) {
            processed++;
            if (out.status === 'fulfilled') {
              if (out.value.inserted) inserted++;
              if (out.value.updated) updated++;
              if (out.value.duplicateFlagged) duplicates++;
            } else {
              errors++;
              lastError = String(out.reason?.message || out.reason || 'Upsert failed').slice(0, 900);
            }
          }
        }

        lastCompletedPage = page;
        totalSynced += paged.items.length;

        await stateRef.set({
          provider,
          category,
          lastCompletedPage,
          totalSynced,
          lastStatus: 'RUNNING',
          lastError,
          lastSyncedAt: FieldValue.serverTimestamp(),
          updatedAt: FieldValue.serverTimestamp()
        });

        await jobRef.update({
          status: 'RUNNING',
          currentPage: page,
          maxPages: endPage,
          processedCount: processed,
          insertedCount: inserted,
          updatedCount: updated,
          duplicateCandidateCount: duplicates,
          errorCount: errors,
          lastError,
          updatedAt: FieldValue.serverTimestamp()
        });

        await this.writeLog(jobId, 'INFO', `Synced page ${page}: +${inserted} new, ${updated} upd, ${duplicates} dupes`, page);

        if (!paged.hasNextPage) break;
        await sleep(provider === 'ANILIST' ? 750 : 300);
      }

      await jobRef.update({
        status: finalStatus,
        currentPage: lastCompletedPage,
        maxPages: endPage,
        processedCount: processed,
        insertedCount: inserted,
        updatedCount: updated,
        duplicateCandidateCount: duplicates,
        errorCount: errors,
        lastError,
        updatedAt: FieldValue.serverTimestamp()
      });

      await stateRef.set({
        provider,
        category,
        lastCompletedPage,
        totalSynced,
        lastStatus: finalStatus,
        lastError,
        lastSyncedAt: FieldValue.serverTimestamp(),
        updatedAt: FieldValue.serverTimestamp()
      });

      return { jobId, status: finalStatus, processed, inserted, updated, duplicates, errors };
    } catch (err) {
      lastError = String(err?.message || err).slice(0, 900);
      await jobRef.update({
        status: 'FAILED',
        errorCount: errors + 1,
        lastError,
        updatedAt: FieldValue.serverTimestamp()
      });
      await this.writeLog(jobId, 'ERROR', lastError, lastCompletedPage);
      throw err;
    } finally {
      this.activeControl = { running: false, pause: false, cancel: false, jobId: '' };
    }
  }

  async fetchPage(provider, category, page) {
    if (provider === 'ANILIST') return fetchAniListPage(page);
    if (provider === 'TMDB') return fetchTmdbPage(category, page);
    if (provider === 'MOVIEBOX') return page === 1 ? fetchMovieBoxHomePage() : { items: [], page, hasNextPage: false };
    throw new Error(`Unsupported provider: ${provider}`);
  }

  async upsertItem(incoming) {
    const candidates = await this.findCandidates(incoming);
    const match = findBestMatch(incoming, candidates);

    if (match.type === 'EXACT') {
      const merged = mergeRecords(match.existing, incoming);
      await this.saveMediaDoc(merged, false);
      await this.saveExternalIds(merged);
      return { inserted: false, updated: true, duplicateFlagged: false };
    }

    if (match.type === 'FUZZY_DUPLICATE') {
      const created = mergeRecords(null, incoming);
      await this.saveMediaDoc(created, true);
      await this.saveExternalIds(created);
      await this.recordDuplicateCandidate(match.existing, incoming, match.similarityScore);
      return { inserted: true, updated: false, duplicateFlagged: true };
    }

    const created = mergeRecords(null, incoming);
    const existingSnap = await this.db.collection('media').doc(created.id).get();
    if (existingSnap.exists) {
      const merged = mergeRecords({ id: existingSnap.id, ...existingSnap.data() }, incoming);
      await this.saveMediaDoc(merged, false);
      await this.saveExternalIds(merged);
      return { inserted: false, updated: true, duplicateFlagged: false };
    }
    await this.saveMediaDoc(created, true);
    await this.saveExternalIds(created);
    return { inserted: true, updated: false, duplicateFlagged: false };
  }

  async findCandidates(incoming) {
    const map = new Map();
    const lookups = [];
    if (incoming.tmdbId) lookups.push(sanitizeId(`tmdb_${incoming.mediaType.toLowerCase()}_${incoming.tmdbId}`, 'ext'));
    if (incoming.anilistId) lookups.push(sanitizeId(`anilist_anime_${incoming.anilistId}`, 'ext'));
    if (incoming.movieboxId) lookups.push(sanitizeId(`moviebox_${incoming.mediaType.toLowerCase()}_${incoming.movieboxId}`, 'ext'));
    if (incoming.imdbId) lookups.push(sanitizeId(`imdb_${incoming.mediaType.toLowerCase()}_${incoming.imdbId}`, 'ext'));

    for (const key of lookups) {
      const extSnap = await this.db.collection('external_ids').doc(key).get();
      if (extSnap.exists && extSnap.data()?.mediaId) {
        const mSnap = await this.db.collection('media').doc(extSnap.data().mediaId).get();
        if (mSnap.exists) map.set(mSnap.id, { id: mSnap.id, ...mSnap.data() });
      }
    }

    const firstToken = normalizeTitle(incoming.title).split(' ').find((w) => w.length >= 2);
    if (firstToken) {
      const qSnap = await this.db.collection('media').where('searchTokens', 'array-contains', firstToken).limit(15).get();
      for (const d of qSnap.docs) map.set(d.id, { id: d.id, ...d.data() });
    }
    return Array.from(map.values());
  }

  async saveMediaDoc(record, isCreate) {
    const { id, ...fields } = record;
    const payload = {
      ...fields,
      updatedAt: FieldValue.serverTimestamp(),
      lastSyncedAt: FieldValue.serverTimestamp()
    };
    const ref = this.db.collection('media').doc(id);
    if (isCreate) {
      await ref.set({ ...payload, createdAt: FieldValue.serverTimestamp() });
    } else {
      await ref.update(payload);
    }
  }

  async saveExternalIds(record) {
    const pairs = [
      ['TMDB', record.tmdbId],
      ['ANILIST', record.anilistId],
      ['MOVIEBOX', record.movieboxId],
      ['IMDB', record.imdbId]
    ].filter(([, val]) => Boolean(val));

    for (const [provider, externalId] of pairs) {
      const key = sanitizeId(`${provider.toLowerCase()}_${record.mediaType.toLowerCase()}_${externalId}`, 'ext');
      await this.db.collection('external_ids').doc(key).set({
        mediaId: record.id,
        provider,
        externalId: String(externalId).slice(0, 128),
        mediaType: record.mediaType,
        updatedAt: FieldValue.serverTimestamp()
      });
    }
  }

  async recordDuplicateCandidate(existing, incoming, similarityScore) {
    const extId = incoming.tmdbId || incoming.anilistId || incoming.movieboxId || 'unknown';
    const docId = sanitizeId(`dup_${existing.id.slice(0, 40)}_${extId.slice(0, 40)}`, 'dup');
    await this.db.collection('duplicate_candidates').doc(docId).set({
      existingMediaId: existing.id,
      existingTitle: String(existing.title || 'Untitled').slice(0, 240),
      incomingProvider: incoming.primaryProvider,
      incomingExternalId: String(extId).slice(0, 128),
      incomingTitle: String(incoming.title || 'Untitled').slice(0, 240),
      incomingYear: Number(incoming.releaseYear || 0),
      mediaType: incoming.mediaType,
      similarityScore: Math.max(0, Math.min(1, similarityScore)),
      status: 'PENDING',
      createdAt: FieldValue.serverTimestamp(),
      updatedAt: FieldValue.serverTimestamp()
    });
  }

  async writeLog(jobId, level, message, page) {
    const logId = `log_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
    await this.db.collection('ingestion_jobs').doc(jobId).collection('logs').doc(logId).set({
      level,
      message: String(message || 'Event').slice(0, 1000),
      page: Math.max(0, Math.min(5000, Number(page) || 0)),
      createdAt: FieldValue.serverTimestamp()
    });
  }
}

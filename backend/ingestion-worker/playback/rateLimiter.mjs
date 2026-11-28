/**
 * Lightweight, memory-bounded per-client sliding-window rate limiter for
 * expensive CineVault playback resolution routes (`/api/playback/sources/*`,
 * `/api/playback/availability/*`). Zero external dependencies.
 */

export class FixedWindowRateLimiter {
  constructor({
    windowMs = 60_000,
    maxRequests = 30,
    maxTrackedKeys = 5_000
  } = {}) {
    this.windowMs = Math.max(1_000, Number(windowMs) || 60_000);
    this.maxRequests = Math.max(1, Number(maxRequests) || 30);
    this.maxTrackedKeys = Math.max(100, Number(maxTrackedKeys) || 5_000);
    this.buckets = new Map();
    this.lastSweepAt = Date.now();
  }

  consume(key) {
    const now = Date.now();
    this.sweepIfNeeded(now);

    const safeKey = String(key || 'anonymous').slice(0, 128);
    let entry = this.buckets.get(safeKey);
    if (!entry || now >= entry.resetAt) {
      if (!entry && this.buckets.size >= this.maxTrackedKeys) {
        // Evict oldest key to keep memory strictly bounded
        const oldestKey = this.buckets.keys().next().value;
        if (oldestKey !== undefined) this.buckets.delete(oldestKey);
      }
      entry = { count: 0, resetAt: now + this.windowMs };
      this.buckets.set(safeKey, entry);
    }

    entry.count += 1;
    const remaining = Math.max(0, this.maxRequests - entry.count);
    const retryAfterSec = Math.max(1, Math.ceil((entry.resetAt - now) / 1000));

    return {
      allowed: entry.count <= this.maxRequests,
      limit: this.maxRequests,
      remaining,
      retryAfterSec
    };
  }

  sweepIfNeeded(now) {
    if (now - this.lastSweepAt < this.windowMs) return;
    this.lastSweepAt = now;
    for (const [k, v] of this.buckets.entries()) {
      if (now >= v.resetAt) this.buckets.delete(k);
    }
  }
}

export function extractClientKey(req, authenticatedUid = '') {
  if (authenticatedUid) return `uid:${authenticatedUid}`;
  const forwarded = String(req?.headers?.['x-forwarded-for'] || '').split(',')[0].trim();
  const realIp = String(req?.headers?.['x-real-ip'] || '').trim();
  const remote = String(req?.socket?.remoteAddress || 'unknown').trim();
  return `ip:${forwarded || realIp || remote}`;
}

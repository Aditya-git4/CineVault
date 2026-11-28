/**
 * PlaybackHealthMonitor — probes all independent playback providers in parallel,
 * isolates failures, and records timestamps for the Server diagnostics UI.
 */

export class PlaybackHealthMonitor {
  constructor(providers = []) {
    this.providers = providers;
    this.lastChecks = new Map();
  }

  async checkAll() {
    const checkedAt = new Date().toISOString();
    const results = await Promise.all(
      this.providers.map(async (provider) => {
        try {
          const res = await provider.checkHealth();
          const record = {
            id: provider.id,
            name: provider.displayName,
            supportedMediaTypes: provider.supportedMediaTypes,
            ...res,
            lastCheckedAt: checkedAt,
            lastHealthyAt: res.healthy
              ? checkedAt
              : (this.lastChecks.get(provider.id)?.lastHealthyAt || null)
          };
          this.lastChecks.set(provider.id, record);
          return record;
        } catch (err) {
          const record = {
            id: provider.id,
            name: provider.displayName,
            supportedMediaTypes: provider.supportedMediaTypes,
            healthy: false,
            configured: provider.isConfigured,
            enabled: provider.enabled,
            message: err?.message || 'Health check failed',
            lastCheckedAt: checkedAt,
            lastHealthyAt: this.lastChecks.get(provider.id)?.lastHealthyAt || null
          };
          this.lastChecks.set(provider.id, record);
          return record;
        }
      })
    );

    const healthyCount = results.filter((r) => r.healthy).length;
    const enabledCount = results.filter((r) => r.enabled).length;

    return {
      status: healthyCount > 0 ? 'healthy' : enabledCount > 0 ? 'degraded' : 'unconfigured',
      checkedAt,
      healthyProviderCount: healthyCount,
      enabledProviderCount: enabledCount,
      providers: results
    };
  }

  getCachedSummary() {
    return this.providers.map((provider) => {
      const cached = this.lastChecks.get(provider.id);
      return cached || {
        id: provider.id,
        name: provider.displayName,
        supportedMediaTypes: provider.supportedMediaTypes,
        configured: provider.isConfigured,
        enabled: provider.enabled,
        healthy: null,
        message: provider.enabled ? 'Not checked yet' : 'Not configured / disabled',
        lastCheckedAt: null,
        lastHealthyAt: null
      };
    });
  }
}

import type { StorageAdapter } from './core/types';

export interface D1PreparedStatementLike {
  bind(...values: unknown[]): D1PreparedStatementLike;
  first<T = Record<string, unknown>>(): Promise<T | null>;
  run(): Promise<unknown>;
}

export interface D1DatabaseLike {
  prepare(query: string): D1PreparedStatementLike;
  exec(query: string): Promise<unknown>;
}

export interface KVNamespaceLike {
  get(key: string): Promise<string | null>;
  put(key: string, value: string, options?: { expirationTtl?: number }): Promise<void>;
  delete(key: string): Promise<void>;
}

export interface CloudflareEnv {
  ASSETS?: { fetch(request: Request): Promise<Response> };
  DB?: D1DatabaseLike;
  MK_KV?: KVNamespaceLike;
  MKPLAYER_PASSWORD?: string;
  NETEASE_COOKIE?: string;
  GD_MUSIC_API?: string;
  MUSIC_SOURCES?: string;
  FORCE_HTTPS?: string;
  ENABLE_JSONP?: string;
  CORS_ORIGIN?: string;
  CACHE_TTL_SECONDS?: string;
}

const memoryStore = new Map<string, { value: string; expiresAt: number | null }>();

class MemoryStorageAdapter implements StorageAdapter {
  readonly backendName = 'memory';

  async getJson<T>(key: string): Promise<T | null> {
    const entry = memoryStore.get(key);
    if (!entry) return null;
    if (entry.expiresAt !== null && entry.expiresAt <= Date.now()) {
      memoryStore.delete(key);
      return null;
    }
    try {
      return JSON.parse(entry.value) as T;
    } catch {
      return null;
    }
  }

  async putJson<T>(key: string, value: T, ttlSeconds?: number): Promise<void> {
    const now = Date.now();
    if (memoryStore.size >= 500) {
      for (const [k, v] of memoryStore) {
        if (v.expiresAt !== null && v.expiresAt <= now) memoryStore.delete(k);
      }
      if (memoryStore.size >= 500) {
        const oldest = memoryStore.keys().next().value;
        if (oldest !== undefined) memoryStore.delete(oldest);
      }
    }
    const expiresAt = ttlSeconds && ttlSeconds > 0 ? now + ttlSeconds * 1000 : null;
    memoryStore.set(key, { value: JSON.stringify(value), expiresAt });
  }

  async deleteKey(key: string): Promise<void> {
    memoryStore.delete(key);
  }
}

class CfKvStorageAdapter implements StorageAdapter {
  readonly backendName = 'cloudflare-kv';

  constructor(private readonly kv: KVNamespaceLike) {}

  async getJson<T>(key: string): Promise<T | null> {
    const raw = await this.kv.get(key);
    if (raw === null) return null;
    try {
      return JSON.parse(raw) as T;
    } catch {
      return null;
    }
  }

  async putJson<T>(key: string, value: T, ttlSeconds?: number): Promise<void> {
    const opts = ttlSeconds && ttlSeconds > 0 ? { expirationTtl: Math.max(60, Math.floor(ttlSeconds)) } : undefined;
    await this.kv.put(key, JSON.stringify(value), opts);
  }

  async deleteKey(key: string): Promise<void> {
    await this.kv.delete(key);
  }
}

class D1StorageAdapter implements StorageAdapter {
  readonly backendName = 'cloudflare-d1';
  private static tableReady = false;
  private static writeCounter = 0;

  constructor(private readonly db: D1DatabaseLike) {}

  private async ensureTable(): Promise<void> {
    if (D1StorageAdapter.tableReady) return;
    await this.db.exec(
      'CREATE TABLE IF NOT EXISTS mk_kv (key TEXT PRIMARY KEY, value TEXT NOT NULL, expires_at INTEGER)'
    );
    D1StorageAdapter.tableReady = true;
  }

  async getJson<T>(key: string): Promise<T | null> {
    await this.ensureTable();
    const row = await this.db
      .prepare('SELECT value, expires_at FROM mk_kv WHERE key = ?')
      .bind(key)
      .first<{ value: string; expires_at: number | null }>();
    if (!row) return null;
    if (row.expires_at !== null && row.expires_at <= Math.floor(Date.now() / 1000)) {
      await this.deleteKey(key).catch(() => {});
      return null;
    }
    try {
      return JSON.parse(row.value) as T;
    } catch {
      return null;
    }
  }

  async putJson<T>(key: string, value: T, ttlSeconds?: number): Promise<void> {
    await this.ensureTable();
    const nowSec = Math.floor(Date.now() / 1000);
    const expiresAt = ttlSeconds && ttlSeconds > 0 ? nowSec + Math.floor(ttlSeconds) : null;
    await this.db
      .prepare(
        'INSERT INTO mk_kv (key, value, expires_at) VALUES (?, ?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value, expires_at = excluded.expires_at'
      )
      .bind(key, JSON.stringify(value), expiresAt)
      .run();
    if (expiresAt !== null && ++D1StorageAdapter.writeCounter % 20 === 0) {
      await this.db
        .prepare('DELETE FROM mk_kv WHERE expires_at IS NOT NULL AND expires_at <= ?')
        .bind(nowSec)
        .run()
        .catch(() => {});
    }
  }

  async deleteKey(key: string): Promise<void> {
    await this.ensureTable();
    await this.db.prepare('DELETE FROM mk_kv WHERE key = ?').bind(key).run();
  }
}

/** 优先使用强一致性的 D1（SQLite），其次 Cloudflare KV，本地未绑定时自动回退内存存储。 */
export function createCloudflareStorage(env: CloudflareEnv): StorageAdapter {
  if (env.DB) return new D1StorageAdapter(env.DB);
  if (env.MK_KV) return new CfKvStorageAdapter(env.MK_KV);
  return new MemoryStorageAdapter();
}

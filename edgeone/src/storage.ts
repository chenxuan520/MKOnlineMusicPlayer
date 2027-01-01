import type { StorageAdapter } from './core/types';

export interface EdgeOneKvNamespaceLike {
  get(key: string): Promise<string | null>;
  put(key: string, value: string): Promise<void>;
  delete?(key: string): Promise<void>;
}

export interface EdgeOneContext {
  request: Request;
  params?: Record<string, string>;
  env?: Record<string, unknown>;
  waitUntil?: (promise: Promise<unknown>) => void;
}

// 声明 EdgeOne Pages 控制台绑定的全局 KV 变量名（默认绑定变量名为 MK_KV）
declare const MK_KV: EdgeOneKvNamespaceLike | undefined;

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

interface TtlEnvelope<T> {
  __mk_ttl__: 1;
  exp: number;
  v: T;
}

function isTtlEnvelope(obj: unknown): obj is TtlEnvelope<unknown> {
  return (
    typeof obj === 'object' &&
    obj !== null &&
    (obj as Record<string, unknown>).__mk_ttl__ === 1 &&
    typeof (obj as Record<string, unknown>).exp === 'number'
  );
}

/**
 * EdgeOne KV 存储适配器：
 * - 永久数据（如 mkplayer:collections / mkplayer:removed）直接以标准 JSON 数组落盘，方便在控制台或脚本导入导出
 * - 带 TTL 的短时缓存使用轻量信封记录过期时间，不依赖不同版本的 KV put 选项差异
 */
class EdgeOneKvStorageAdapter implements StorageAdapter {
  readonly backendName = 'edgeone-kv';
  // 同 isolate 内按 KV 实例隔离，对永久键（收藏/失效记录）做 65s 写穿缓存（含删除负缓存），
  // 规避 EdgeOne KV ~60s 最终一致性导致连续操作互相覆盖
  private static writeThrough = new WeakMap<
    EdgeOneKvNamespaceLike,
    Map<string, { value: string | null; expiresAt: number }>
  >();

  constructor(private readonly kv: EdgeOneKvNamespaceLike) {}

  private cacheMap(): Map<string, { value: string | null; expiresAt: number }> {
    let m = EdgeOneKvStorageAdapter.writeThrough.get(this.kv);
    if (!m) {
      m = new Map();
      EdgeOneKvStorageAdapter.writeThrough.set(this.kv, m);
    }
    return m;
  }

  async getJson<T>(key: string): Promise<T | null> {
    const cache = this.cacheMap();
    const wt = cache.get(key);
    if (wt) {
      if (wt.expiresAt > Date.now()) {
        if (wt.value === null) return null;
        try {
          return JSON.parse(wt.value) as T;
        } catch {
          cache.delete(key);
        }
      } else {
        cache.delete(key);
      }
    }
    const raw = await this.kv.get(key);
    if (raw === null || raw === undefined) return null;
    try {
      const parsed = JSON.parse(raw);
      if (isTtlEnvelope(parsed)) {
        if (parsed.exp <= Date.now()) {
          if (this.kv.delete) await this.kv.delete(key).catch(() => {});
          return null;
        }
        return parsed.v as T;
      }
      return parsed as T;
    } catch {
      return null;
    }
  }

  async putJson<T>(key: string, value: T, ttlSeconds?: number): Promise<void> {
    if (ttlSeconds && ttlSeconds > 0) {
      const envelope: TtlEnvelope<T> = {
        __mk_ttl__: 1,
        exp: Date.now() + Math.floor(ttlSeconds) * 1000,
        v: value,
      };
      await this.kv.put(key, JSON.stringify(envelope));
      this.cacheMap().delete(key);
      return;
    }
    const serialized = JSON.stringify(value);
    await this.kv.put(key, serialized);
    this.cacheMap().set(key, { value: serialized, expiresAt: Date.now() + 65_000 });
  }

  async deleteKey(key: string): Promise<void> {
    if (key.startsWith('mkplayer:cache:')) {
      this.cacheMap().delete(key);
    } else {
      this.cacheMap().set(key, { value: null, expiresAt: Date.now() + 65_000 });
    }
    if (this.kv.delete) {
      await this.kv.delete(key);
    }
  }
}

function isKvLike(val: unknown): val is EdgeOneKvNamespaceLike {
  return (
    typeof val === 'object' &&
    val !== null &&
    typeof (val as EdgeOneKvNamespaceLike).get === 'function' &&
    typeof (val as EdgeOneKvNamespaceLike).put === 'function'
  );
}

/**
 * 自动探测 EdgeOne KV 绑定：
 * 1. EdgeOne Pages 控制台绑定的全局变量 `MK_KV`（官方默认注入方式）
 * 2. `context.env.MK_KV`（兼容部分 CLI / 模拟环境）
 * 3. `globalThis.MK_KV`
 * 若未绑定，则自动降级为内存存储并附带 `X-MKPlayer-Storage: memory` 响应头提示。
 */
export function createEdgeOneStorage(context?: EdgeOneContext): StorageAdapter {
  if (typeof MK_KV !== 'undefined' && isKvLike(MK_KV)) {
    return new EdgeOneKvStorageAdapter(MK_KV);
  }
  const envKv = context?.env?.MK_KV;
  if (isKvLike(envKv)) {
    return new EdgeOneKvStorageAdapter(envKv);
  }
  const globalKv = (globalThis as Record<string, unknown>).MK_KV;
  if (isKvLike(globalKv)) {
    return new EdgeOneKvStorageAdapter(globalKv);
  }
  return new MemoryStorageAdapter();
}

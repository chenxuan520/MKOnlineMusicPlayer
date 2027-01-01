import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const eoRoot = path.resolve(__dirname, '..');

const apiMod = await import(path.join(eoRoot, 'edge-functions/api.js'));
const defaultMod = await import(path.join(eoRoot, 'edge-functions/[[default]].js'));

function createMockEdgeOneKv() {
  const store = new Map();
  return {
    store,
    async get(key) {
      return store.has(key) ? store.get(key) : null;
    },
    async put(key, val) {
      store.set(key, val);
    },
    async delete(key) {
      store.delete(key);
    },
  };
}

test('edgeone bundled edge-functions/api.js: global MK_KV binding, sources, auth, collections & raw JSON format', async () => {
  const mockKv = createMockEdgeOneKv();
  // 模拟腾讯云 EdgeOne Pages 控制台将 KV 命名空间注入为全局变量 MK_KV
  globalThis.MK_KV = mockKv;
  try {
    const healthRes = await apiMod.onRequest({
      request: new Request('https://music.edgeone.app/api?types=health'),
      env: { MKPLAYER_PASSWORD: 'eo-password' },
    });
    assert.equal(healthRes.status, 200);
    assert.equal(healthRes.headers.get('X-MKPlayer-Storage'), 'edgeone-kv');
    const health = await healthRes.json();
    assert.equal(health.ok, true);
    assert.equal(health.runtime, 'tencent-edgeone');
    assert.equal(health.storage, 'edgeone-kv');

    // Sources
    const srcRes = await apiMod.onRequest({
      request: new Request('https://music.edgeone.app/api?types=sources'),
      env: {},
    });
    const srcJson = await srcRes.json();
    assert.equal(srcJson.success, true);
    assert.equal(srcJson.sources[0].id, 'all');

    // Auth
    const authOk = await apiMod.onRequest({
      request: new Request('https://music.edgeone.app/api', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: 'types=auth&password=eo-password',
      }),
      env: { MKPLAYER_PASSWORD: 'eo-password' },
    });
    assert.equal((await authOk.json()).success, true);

    // Collections add + verify raw JSON stored cleanly in MK_KV
    const addRes = await apiMod.onRequest({
      request: new Request('https://music.edgeone.app/api', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({
          types: 'collections',
          action: 'add',
          id: 'song-1',
          source: 'joox',
          name: '七里香',
          artist: '周杰伦',
        }).toString(),
      }),
      env: {},
    });
    assert.equal((await addRes.json()).success, true);

    // 确认 KV 中永久收藏键直接以原始 JSON 数组存储（无 TTL 信封包裹，便于导入导出）
    const rawStored = JSON.parse(mockKv.store.get('mkplayer:collections'));
    assert.ok(Array.isArray(rawStored));
    assert.equal(rawStored.length, 1);
    assert.equal(rawStored[0].name, '七里香');

    // Replace in-place via [[default]].js handling /api.php directly
    const repRes = await defaultMod.onRequest({
      request: new Request('https://music.edgeone.app/api.php', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({
          types: 'collections',
          action: 'replace',
          old_id: 'song-1',
          old_source: 'joox',
          id: 'song-2',
          source: 'kuwo',
          name: '七里香',
          artist: '周杰伦',
        }).toString(),
      }),
      env: {},
    });
    assert.equal((await repRes.json()).success, true);

    const listRes = await defaultMod.onRequest({
      request: new Request('https://music.edgeone.app/api.php?types=collections&action=list'),
      env: {},
    });
    const listJson = await listRes.json();
    assert.deepEqual(listJson.collections.map((c) => `${c.source}:${c.id}`), ['kuwo:song-2']);

    const remRes = await defaultMod.onRequest({
      request: new Request('https://music.edgeone.app/api.php?types=collections&action=removed_list'),
      env: {},
    });
    const remJson = await remRes.json();
    assert.equal(remJson.removed.length, 1);
    assert.equal(remJson.removed[0].id, 'song-1');

    // 验证 EdgeOne KV 写后立刻读走本机 write-through 缓存（即使远端 KV 返回滞后旧值也不丢新写入）
    const staleKv = {
      data: new Map(),
      async get() {
        // 模拟边缘节点最终一致性延迟：始终返回空
        return null;
      },
      async put(k, v) {
        this.data.set(k, v);
      },
      async delete(k) {
        this.data.delete(k);
      },
    };
    globalThis.MK_KV = staleKv;
    const addStale = await apiMod.onRequest({
      request: new Request('https://music.edgeone.app/api', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({
          types: 'collections',
          action: 'add',
          id: 'song-wt',
          source: 'netease',
          name: '夜曲',
          artist: '周杰伦',
        }).toString(),
      }),
      env: {},
    });
    assert.equal((await addStale.json()).success, true);
    const listStale = await apiMod.onRequest({
      request: new Request('https://music.edgeone.app/api?types=collections&action=list'),
      env: {},
    });
    const listStaleJson = await listStale.json();
    assert.equal(listStaleJson.collections.some((c) => c.id === 'song-wt'), true);
  } finally {
    delete globalThis.MK_KV;
  }
});

test('edgeone [[default]].js returns 404 for unknown paths and supports context.env.MK_KV fallback', async () => {
  const notFound = await defaultMod.onRequest({
    request: new Request('https://music.edgeone.app/nonexistent-page'),
    env: {},
  });
  assert.equal(notFound.status, 404);

  const envKv = createMockEdgeOneKv();
  const res = await defaultMod.onRequest({
    request: new Request('https://music.edgeone.app/api.php?types=health'),
    env: { MK_KV: envKv },
  });
  assert.equal((await res.json()).storage, 'edgeone-kv');
});

test('edgeone build output: dist/ contains static assets and zero PHP/bak files, edge-functions/ exists', () => {
  const distDir = path.join(eoRoot, 'dist');
  assert.equal(fs.existsSync(path.join(distDir, 'index.html')), true);
  assert.equal(fs.existsSync(path.join(distDir, 'js/ajax.js')), true);
  assert.equal(fs.existsSync(path.join(distDir, 'js/musicList.js.bak')), false);
  assert.equal(fs.existsSync(path.join(distDir, 'api.php')), false);
  const plugnsDir = path.join(distDir, 'plugns');
  if (fs.existsSync(plugnsDir)) {
    const entries = fs.readdirSync(plugnsDir);
    assert.equal(entries.some((e) => e.endsWith('.php')), false);
  }
  assert.equal(fs.existsSync(path.join(eoRoot, 'edge-functions/api.js')), true);
  assert.equal(fs.existsSync(path.join(eoRoot, 'edge-functions/[[default]].js')), true);
});

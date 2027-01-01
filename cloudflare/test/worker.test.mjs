import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const cfRoot = path.resolve(__dirname, '..');

// 用 esbuild 在内存中把 TypeScript Worker 源码编译到临时 ESM 模块以供 Node 22 直接测试
const tmpBundle = path.join(cfRoot, '.test-bundle.mjs');
await build({
  entryPoints: [path.join(cfRoot, 'src/index.ts')],
  bundle: true,
  format: 'esm',
  target: 'es2022',
  platform: 'neutral',
  outfile: tmpBundle,
});
const tmpCoreBundle = path.join(cfRoot, '.test-core.mjs');
await build({
  entryPoints: [
    path.join(cfRoot, 'src/core/crypto.ts'),
    path.join(cfRoot, 'src/core/matcher.ts'),
    path.join(cfRoot, 'src/core/sources.ts'),
  ],
  bundle: true,
  format: 'esm',
  target: 'es2022',
  platform: 'neutral',
  outdir: path.join(cfRoot, '.test-core-out'),
});

const workerMod = await import(tmpBundle);
const cryptoMod = await import(path.join(cfRoot, '.test-core-out/crypto.js'));
const matcherMod = await import(path.join(cfRoot, '.test-core-out/matcher.js'));
const sourcesMod = await import(path.join(cfRoot, '.test-core-out/sources.js'));

test.after(() => {
  fs.rmSync(tmpBundle, { force: true });
  fs.rmSync(path.join(cfRoot, '.test-core-out'), { recursive: true, force: true });
});

function createMockD1() {
  const rows = new Map();
  return {
    rows,
    async exec(_sql) {
      return { success: true };
    },
    prepare(sql) {
      return {
        async run() {
          return { success: true };
        },
        bind(...args) {
          return {
            async first() {
              if (sql.includes('SELECT')) {
                return rows.get(args[0]) ?? null;
              }
              return null;
            },
            async run() {
              if (sql.includes('INSERT')) {
                rows.set(args[0], { value: args[1], expires_at: args[2] });
              } else if (sql.includes('DELETE')) {
                rows.delete(args[0]);
              }
              return { success: true };
            },
          };
        },
      };
    },
  };
}

function createMockKv() {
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

test('crypto: RFC 1321 MD5, neteaseEncryptId, weapi RSA/AES, timingSafeEqual', async () => {
  assert.equal(cryptoMod.md5Hex(''), 'd41d8cd98f00b204e9800998ecf8427e');
  assert.equal(cryptoMod.md5Hex('abc'), '900150983cd24fb0d6963f7d28e17f72');
  assert.equal(cryptoMod.md5Hex('message digest'), 'f96b697d7cb7938d525a2f31aaf161d0');

  // 网易云已知 picId 加密结果与 PHP/Python 参考实现逐字节对齐
  const enc = cryptoMod.neteaseEncryptId('109951163075037151');
  assert.equal(enc, 'TKpkM3uGzr_5EfH7AWvlfg==');

  const weapi = await cryptoMod.encryptNeteaseWeapi({ s: '晴天', type: 1 });
  assert.ok(weapi.params.length > 20);
  assert.equal(weapi.encSecKey.length, 256);
  assert.match(weapi.encSecKey, /^[0-9a-f]{256}$/);

  assert.equal(cryptoMod.timingSafeEqual('123456', '123456'), true);
  assert.equal(cryptoMod.timingSafeEqual('123456', '123457'), false);
  assert.equal(cryptoMod.timingSafeEqual('123456', '12345'), false);
});

test('matcher: anti-DJ/Live/Speedup heavy penalty, mild cover penalty, query exemption', () => {
  const studio = { name: '晴天', artist: ['周杰伦'], album: '叶惠美' };
  const cover = { name: '晴天 (翻唱)', artist: ['某歌手'], album: '翻唱集' };
  const dj = { name: '晴天 (DJ慢摇版)', artist: ['DJ小哥'], album: '热歌' };
  const live = { name: '晴天 (Live)', artist: ['周杰伦'], album: '演唱会' };
  const speedup = { name: '晴天 (0.8x 降速版)', artist: ['周杰伦'], album: '抖音热歌' };

  const sStudio = matcherMod.scoreCandidate(studio, '晴天', '周杰伦');
  const sCover = matcherMod.scoreCandidate(cover, '晴天', '周杰伦');
  const sDj = matcherMod.scoreCandidate(dj, '晴天', '周杰伦');
  const sLive = matcherMod.scoreCandidate(live, '晴天', '周杰伦');
  const sSpeed = matcherMod.scoreCandidate(speedup, '晴天', '周杰伦');

  assert.ok(sStudio > sCover, `studio(${sStudio}) > cover(${sCover})`);
  assert.ok(sCover > sDj, `cover(${sCover}) > dj(${sDj})`);
  assert.ok(sDj < 0 && sLive < 0 && sSpeed < 0);

  // 主动搜 DJ 时豁免同族词（慢摇）惩罚
  const sDjQuery = matcherMod.scoreCandidate(dj, '晴天 DJ', '');
  assert.ok(sDjQuery >= 0, `expected non-negative score when querying DJ, got ${sDjQuery}`);

  // 关闭过滤开关（filterJunk=false）时不降权 Live / DJ / 变速
  const sLiveNoFilter = matcherMod.scoreCandidate(live, '晴天', '周杰伦', false);
  const sDjNoFilter = matcherMod.scoreCandidate(dj, '晴天', '周杰伦', false);
  assert.ok(sLiveNoFilter > 0 && sDjNoFilter > 0, `expected positive score when filterJunk=false, got live=${sLiveNoFilter} dj=${sDjNoFilter}`);

  // “原唱”不再被误扣分，且 8d/ktv 词边界不误伤正常单词
  const yuanChang = { name: '晴天 (原唱版)', artist: ['周杰伦'], album: '叶惠美' };
  const sYuan = matcherMod.scoreCandidate(yuanChang, '晴天', '周杰伦', true);
  assert.ok(sYuan > 0, `expected positive score for 原唱, got ${sYuan}`);
  const normal18d = { name: '18days', artist: ['Band'], album: 'Album' };
  assert.ok(matcherMod.scoreCandidate(normal18d, '18days', 'Band', true) > 0);
});

test('helpers: kuwo single-quote JSON, SSRF guard, Bilibili host whitelist', () => {
  const kwRaw = "{'abslist':[{'SONGNAME':'Don't Stop \"Now\" \\& Go','ARTIST':'A\\u0026B'}]}";
  const parsed = JSON.parse(sourcesMod.kuwoSingleQuotedToJson(kwRaw));
  assert.equal(parsed.abslist[0].SONGNAME, 'Don\'t Stop "Now" \\& Go');
  assert.equal(sourcesMod.decodeHtmlEntities(parsed.abslist[0].ARTIST), 'A&B');

  assert.equal(sourcesMod.isPublicHttpUrl('https://music.163.com/song.mp3'), true);
  assert.equal(sourcesMod.isPublicHttpUrl('http://127.0.0.1/secret'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://localhost:8080/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://localhost./a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://sub.localhost/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://169.254.169.254/latest/meta-data/'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://10.0.0.1/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://192.168.1.10/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://[::1]/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://[::127.0.0.1]/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://[64:ff9b::127.0.0.1]/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('http://[::ffff:127.0.0.1]/a'), false);
  assert.equal(sourcesMod.isPublicHttpUrl('file:///etc/passwd'), false);

  assert.equal(sourcesMod.isAllowedBiliHost('https://upos-sz-mirrorcos.bilivideo.com/a.m4s'), true);
  assert.equal(sourcesMod.isAllowedBiliHost('https://bilivideo.com.evil.com/a.m4s'), false);
  assert.equal(sourcesMod.isAllowedBiliHost('https://127.0.0.1/a.m4s'), false);
});

test('cloudflare worker: sources, auth, D1 collections full lifecycle, static assets', async () => {
  const db = createMockD1();
  const env = {
    DB: db,
    MKPLAYER_PASSWORD: 'secret-pass',
    ASSETS: {
      async fetch(req) {
        return new Response(`STATIC:${new URL(req.url).pathname}`, { status: 200 });
      },
    },
  };

  // Static fallback
  const staticRes = await workerMod.default.fetch(new Request('https://example.com/index.html'), env);
  assert.equal(await staticRes.text(), 'STATIC:/index.html');

  // Sources (default: JSONP disabled, same-origin no wildcard CORS)
  const srcRes = await workerMod.default.fetch(new Request('https://example.com/api.php?types=sources&callback=evilCb'), env);
  assert.equal(srcRes.headers.get('X-MKPlayer-Storage'), 'cloudflare-d1');
  assert.equal(srcRes.headers.get('Access-Control-Allow-Origin'), null);
  assert.equal(srcRes.headers.get('Content-Type'), 'application/json; charset=utf-8');
  const srcJson = await srcRes.json();
  assert.equal(srcJson.success, true);
  assert.equal(srcJson.sources[0].id, 'all');
  assert.equal(srcJson.sources.some((s) => s.id === 'gd_netease'), false);

  // Explicit CACHE_TTL_SECONDS='0' resolves to 0 (not 600) & ENABLE_JSONP='true' wraps JSONP
  assert.equal(workerMod.resolveConfig({ CACHE_TTL_SECONDS: '0' }).cacheTtlSeconds, 0);
  const jsonpRes = await workerMod.default.fetch(
    new Request('https://example.com/api.php?types=health&callback=myCb'),
    { ...env, ENABLE_JSONP: 'true' }
  );
  assert.match(await jsonpRes.text(), /^myCb\(\{/);

  // Auth
  const authBad = await workerMod.default.fetch(
    new Request('https://example.com/api.php', {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: 'types=auth&password=wrong',
    }),
    env
  );
  assert.equal((await authBad.json()).success, false);

  const authOk = await workerMod.default.fetch(
    new Request('https://example.com/api.php', {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: 'types=auth&password=secret-pass',
    }),
    env
  );
  assert.equal((await authOk.json()).success, true);

  const postApi = async (data) => {
    const res = await workerMod.default.fetch(
      new Request('https://example.com/api.php', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams(data).toString(),
      }),
      env
    );
    return res.json();
  };

  // Collections: add 2 songs -> list reversed
  assert.equal((await postApi({ types: 'collections', action: 'add', id: '1', source: 'netease', name: '歌A', artist: '歌手A' })).success, true);
  assert.equal((await postApi({ types: 'collections', action: 'add', id: '2', source: 'joox', name: '歌B', artist: '歌手B' })).success, true);
  const listed = await postApi({ types: 'collections', action: 'list' });
  assert.deepEqual(listed.collections.map((c) => c.id), ['2', '1']);

  // Replace missing old_source rejected
  const badReplace = await postApi({ types: 'collections', action: 'replace', old_id: '1', id: '9', source: 'kuwo', name: '歌A' });
  assert.equal(badReplace.success, false);

  // In-place replace preserves display order & archives old song to removed
  const okReplace = await postApi({
    types: 'collections',
    action: 'replace',
    old_id: '1',
    old_source: 'netease',
    id: '9',
    source: 'kuwo',
    name: '歌A',
    artist: '歌手A',
  });
  assert.equal(okReplace.success, true);
  const afterReplace = await postApi({ types: 'collections', action: 'list' });
  assert.deepEqual(afterReplace.collections.map((c) => `${c.source}:${c.id}`), ['joox:2', 'kuwo:9']);

  const removed = await postApi({ types: 'collections', action: 'removed_list' });
  assert.equal(removed.removed.length, 1);
  assert.equal(removed.removed[0].id, '1');
  assert.equal(removed.removed[0].source, 'netease');

  // Reorder
  const reordered = await postApi({
    types: 'collections',
    action: 'reorder',
    collections: JSON.stringify([afterReplace.collections[1], afterReplace.collections[0]]),
  });
  assert.equal(reordered.success, true);
  const afterReorder = await postApi({ types: 'collections', action: 'list' });
  assert.deepEqual(afterReorder.collections.map((c) => c.id), ['9', '2']);
});

test('cloudflare router: aggregate search, download SSRF guard, bili_stream range & redirect guard', async () => {
  const kv = createMockKv();
  const storage = workerMod.createCloudflareStorage({ MK_KV: kv });
  const config = workerMod.resolveConfig({ CACHE_TTL_SECONDS: '0' });

  const mockFetch = async (input, init) => {
    const url = typeof input === 'string' ? input : input.url;
    if (url.includes('music-api.gdstudio.xyz')) {
      return new Response(
        JSON.stringify([
          { id: 'j1', name: '晴天 (DJ慢摇)', artist: ['DJ'], album: '热歌', pic_id: 'p1' },
          { id: 'j2', name: '晴天', artist: ['周杰伦'], album: '叶惠美', pic_id: 'p2' },
        ]),
        { status: 200 }
      );
    }
    if (url.includes('search.kuwo.cn')) {
      return new Response(
        "{'abslist':[{'MUSICRID':'MUSIC_100','SONGNAME':'晴天','ARTIST':'周杰伦','ALBUM':'叶惠美'}]}",
        { status: 200 }
      );
    }
    if (url.includes('x/player/pagelist')) {
      return new Response(JSON.stringify({ data: [{ cid: 999 }] }), { status: 200 });
    }
    if (url.includes('x/player/playurl')) {
      return new Response(
        JSON.stringify({
          data: {
            dash: {
              audio: [
                {
                  bandwidth: 192000,
                  baseUrl: 'https://cn-bj-pcdn.bilivideo.com/a.m4s',
                  backupUrl: ['https://upos-sz-mirrorcos.bilivideo.com/good.m4s'],
                },
              ],
            },
          },
        }),
        { status: 200 }
      );
    }
    if (url.includes('upos-sz-mirrorcos.bilivideo.com/good.m4s')) {
      assert.equal(init?.headers?.Referer, 'https://www.bilibili.com/');
      assert.equal(init?.headers?.Range, 'bytes=0-3');
      return new Response('M4S!', {
        status: 206,
        headers: {
          'content-type': 'application/octet-stream',
          'content-range': 'bytes 0-3/100',
          'content-length': '4',
        },
      });
    }
    return new Response('{}', { status: 404 });
  };

  // Aggregate search ranks clean studio version ahead of DJ
  const aggRes = await workerMod.handleApiRequest(
    new Request('https://example.com/api.php?types=search&source=all&name=%E6%99%B4%E5%A4%A9&per_source=1'),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  const aggList = await aggRes.json();
  assert.equal(aggList.length, 2);
  assert.equal(aggList[0].source, 'joox');
  assert.equal(aggList[0].id, 'j2'); // clean studio beat DJ!
  assert.equal(aggList[1].source, 'kuwo');
  assert.equal(aggList[1].id, '100');

  // bili_stream Range + Content-Type rewrite to audio/mp4 + download attachment
  const biliRes = await workerMod.handleApiRequest(
    new Request('https://example.com/api.php?types=bili_stream&id=BV1xx411c7mD&download=1&filename=%E6%99%B4%E5%A4%A9.m4a', {
      headers: { Range: 'bytes=0-3' },
    }),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  assert.equal(biliRes.status, 206);
  assert.equal(biliRes.headers.get('content-type'), 'audio/mp4');
  assert.match(biliRes.headers.get('content-disposition') || '', /attachment/);
  assert.equal(await biliRes.text(), 'M4S!');

  // download SSRF guard
  const badDl = await workerMod.handleApiRequest(
    new Request('https://example.com/api.php?types=download&url=http://169.254.169.254/a&name=test'),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  assert.equal((await badDl.json()).code, 0);

  // download bili_stream returns absolute attachment URL
  const biliDl = await workerMod.handleApiRequest(
    new Request('https://music.example.com/api.php?types=download&url=api.php%3Ftypes%3Dbili_stream%26id%3DBV1xx411c7mD&name=%E6%99%B4%E5%A4%A9&artist=%E5%91%A8%E6%9D%B0%E4%BC%A6'),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  const biliDlJson = await biliDl.json();
  assert.equal(biliDlJson.code, 1);
  assert.ok(biliDlJson.url.startsWith('https://music.example.com/api.php?types=bili_stream&id=BV1xx411c7mD&download=1'));
  // CACHE_TTL_SECONDS=0 时不应向 KV 写入 bili 缓存键
  assert.equal([...kv.store.keys()].some((k) => k.includes('bili')), false);
});

test('cloudflare router: kuwo lyric rollover/decode, bilibili->netease/lrclib fallback, tencent comments', async () => {
  const kv = createMockKv();
  const storage = workerMod.createCloudflareStorage({ MK_KV: kv });
  const config = workerMod.resolveConfig({ CACHE_TTL_SECONDS: '0' });

  const mockFetch = async (input) => {
    const url = typeof input === 'string' ? input : input.url;
    if (url.includes('songinfoandlrc')) {
      return new Response(
        JSON.stringify({
          data: {
            lrclist: [
              { time: '', lineLyric: 'bad empty time' },
              { time: '-1', lineLyric: 'bad negative time' },
              { time: '59.999', lineLyric: 'Rock &amp; Roll&#39;s' },
            ],
          },
        }),
        { status: 200 }
      );
    }
    if (url.includes('music.163.com/api/search/get/web')) {
      if (decodeURIComponent(url).includes('稻香')) {
        return new Response(
          JSON.stringify({
            result: {
              songs: [{ id: 186016, name: '稻香', artists: [{ name: '周杰伦' }] }],
            },
          }),
          { status: 200 }
        );
      }
      // 模拟“晴天”网易云无结果，触发第二级 LRCLIB 兜底
      return new Response(JSON.stringify({ result: { songs: [] } }), { status: 200 });
    }
    if (url.includes('music.163.com/api/song/lyric?id=186016')) {
      return new Response(
        JSON.stringify({
          lrc: { lyric: '[00:01.00]对这个世界如果你有太多的抱怨' },
          tlyric: { lyric: '' },
        }),
        { status: 200 }
      );
    }
    if (url.includes('lrclib.net/api/search')) {
      assert.doesNotMatch(decodeURIComponent(url), /某搬运UP主/);
      if (decodeURIComponent(url).includes('Anti-Hero')) {
        return new Response(
          JSON.stringify([{ trackName: 'Anti-Hero', syncedLyrics: '[00:02.00]It is me, hi' }]),
          { status: 200 }
        );
      }
      return new Response(
        JSON.stringify([
          { trackName: '', syncedLyrics: '[00:00.50]空标题不应放行' },
          { trackName: '完全无关的歌', syncedLyrics: '[00:01.00]错歌' },
          { trackName: '晴天', syncedLyrics: '[00:05.00]故事的小黄花' },
        ]),
        { status: 200 }
      );
    }
    if (url.includes('fcg_play_single_song.fcg')) {
      return new Response(JSON.stringify({ data: [{ id: 102065756, mid: '0039MnYb0qxYhV' }] }), { status: 200 });
    }
    if (url.includes('fcg_global_comment_h5.fcg')) {
      assert.match(url, /topid=102065756/);
      return new Response(
        JSON.stringify({
          hot_comment: { commentlist: [{ commentid: 'c1', nick: '乐迷', rootcommentcontent: '好听', time: 1700000000 }] },
          comment: { commentlist: [] },
        }),
        { status: 200 }
      );
    }
    return new Response('{}', { status: 404 });
  };

  // Kuwo lyric: 跳过空/负时间，59.999 正确进位为 01:00.00，解码 HTML 实体
  const kwRes = await workerMod.handleApiRequest(
    new Request('https://example.com/api.php?types=lyric&source=kuwo&id=12345'),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  const kwJson = await kwRes.json();
  assert.equal(kwJson.lyric, "[01:00.00]Rock & Roll's");

  // Bilibili lyric Tier 1: 命中网易云免费中文歌词
  const biliNeRes = await workerMod.handleApiRequest(
    new Request(
      'https://example.com/api.php?types=lyric&source=bilibili&id=BV1xx411c7mD&name=' +
        encodeURIComponent('【无损】周杰伦《稻香》') +
        '&artist=' +
        encodeURIComponent('某搬运UP主')
    ),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  assert.equal((await biliNeRes.json()).lyric, '[00:01.00]对这个世界如果你有太多的抱怨');

  // Bilibili lyric Tier 2: 网易云未命中时自动剥离 UP 主、拒绝空标题/错歌，命中 LRCLIB
  const biliLrcRes = await workerMod.handleApiRequest(
    new Request(
      'https://example.com/api.php?types=lyric&source=bilibili&id=BV1xx411c7mD&name=' +
        encodeURIComponent('【4K无损】周杰伦《晴天》官方MV') +
        '&artist=' +
        encodeURIComponent('某搬运UP主')
    ),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  const biliLrcJson = await biliLrcRes.json();
  assert.equal(biliLrcJson.lyric, '[00:05.00]故事的小黄花');

  // 含连字符英文歌名 Anti-Hero 不被误拆
  const hyphenRes = await workerMod.handleApiRequest(
    new Request('https://example.com/api.php?types=lyric&source=audius&id=abc&name=Anti-Hero&artist='),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  assert.equal((await hyphenRes.json()).lyric, '[00:02.00]It is me, hi');

  // Tencent comments: 通过 fcg_play_single_song 获取真实 topid
  const qqCmtRes = await workerMod.handleApiRequest(
    new Request('https://example.com/api.php?types=comments&source=tencent&id=0039MnYb0qxYhV'),
    { config, storage, runtimeName: 'cloudflare-workers', fetcher: mockFetch }
  );
  const qqCmtJson = await qqCmtRes.json();
  assert.equal(qqCmtJson.hot_comment.length, 1);
  assert.equal(qqCmtJson.hot_comment[0].content, '好听');
});

test('cloudflare sync-assets produces public/ with static files and zero PHP/bak files', () => {
  const pubDir = path.join(cfRoot, 'public');
  assert.equal(fs.existsSync(path.join(pubDir, 'index.html')), true);
  assert.equal(fs.existsSync(path.join(pubDir, 'js/ajax.js')), true);
  assert.equal(fs.existsSync(path.join(pubDir, 'js/musicList.js.bak')), false);
  assert.equal(fs.existsSync(path.join(pubDir, 'api.php')), false);
  const plugnsDir = path.join(pubDir, 'plugns');
  if (fs.existsSync(plugnsDir)) {
    const entries = fs.readdirSync(plugnsDir);
    assert.equal(entries.some((e) => e.endsWith('.php')), false);
  }
});

import { handleCollectionsAction, sanitizeSource } from './collections';
import { md5Hex, timingSafeEqual } from './crypto';
import { filterVipSongs, isPublicHttpUrl, MusicEngine } from './sources';
import {
  DEFAULT_GD_API,
  DEFAULT_SOURCES,
  type AppConfig,
  type SourceOption,
  type StorageAdapter,
} from './types';

const JSONP_CALLBACK_RE = /^[a-zA-Z_$][0-9a-zA-Z_$.]*$/;

export function resolveConfig(env: Record<string, string | undefined>, defaults?: { cacheTtlSeconds?: number }): AppConfig {
  const defaultTtl = defaults?.cacheTtlSeconds ?? 600;
  const rawTtl = env.CACHE_TTL_SECONDS;
  const parsedTtl = rawTtl !== undefined && rawTtl.trim() !== '' ? Number.parseInt(rawTtl, 10) : defaultTtl;
  return {
    password: env.MKPLAYER_PASSWORD !== undefined ? env.MKPLAYER_PASSWORD : '123456',
    neteaseCookie: env.NETEASE_COOKIE || '',
    gdMusicApi: env.GD_MUSIC_API || DEFAULT_GD_API,
    sourcesJson: env.MUSIC_SOURCES || '',
    forceHttps: (env.FORCE_HTTPS ?? 'true').toLowerCase() !== 'false',
    enableJsonp: (env.ENABLE_JSONP ?? 'false').toLowerCase() === 'true',
    corsOrigin: (env.CORS_ORIGIN || '').trim(),
    cacheTtlSeconds: Number.isNaN(parsedTtl) ? defaultTtl : Math.max(0, parsedTtl),
  };
}

async function parseRequestParams(request: Request): Promise<Record<string, string>> {
  const params: Record<string, string> = {};
  const url = new URL(request.url);
  url.searchParams.forEach((v, k) => {
    params[k] = v.trim();
  });

  if (request.method === 'POST' || request.method === 'PUT') {
    const ct = (request.headers.get('content-type') || '').toLowerCase();
    try {
      if (ct.includes('application/json')) {
        const body = await request.json();
        if (body && typeof body === 'object' && !Array.isArray(body)) {
          for (const [k, v] of Object.entries(body as Record<string, unknown>)) {
            if (v !== undefined && v !== null) {
              params[k] = typeof v === 'string' ? v.trim() : JSON.stringify(v);
            }
          }
        }
      } else if (ct.includes('multipart/form-data')) {
        const fd = await request.formData();
        fd.forEach((v, k) => {
          if (typeof v === 'string') params[k] = v.trim();
        });
      } else {
        const raw = await request.text();
        if (raw) {
          const sp = new URLSearchParams(raw);
          sp.forEach((v, k) => {
            params[k] = v.trim();
          });
        }
      }
    } catch {
      // 忽略空体或非表单请求体，沿用 query 参数
    }
  }

  return params;
}

function buildJsonResponse(
  rawJson: string,
  options: {
    corsOrigin: string;
    forceHttps: boolean;
    enableJsonp: boolean;
    noHttps?: boolean;
    callback?: string;
    status?: number;
    storageBackend?: string;
  }
): Response {
  let body = rawJson;
  if (options.forceHttps && !options.noHttps) {
    body = body.replace(/http:\\\/\\\//g, 'https:\\/\\/').replace(/http:\/\//g, 'https://');
  }

  const headers = new Headers({
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
  });
  if (options.corsOrigin) {
    headers.set('Access-Control-Allow-Origin', options.corsOrigin);
    headers.set('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
    headers.set('Access-Control-Allow-Headers', 'Content-Type, Range');
  }
  if (options.storageBackend) {
    headers.set('X-MKPlayer-Storage', options.storageBackend);
  }

  const cb = (options.callback || '').trim();
  if (options.enableJsonp && cb && JSONP_CALLBACK_RE.test(cb)) {
    headers.set('Content-Type', 'application/javascript; charset=utf-8');
    return new Response(`${cb}(${body})`, { status: options.status ?? 200, headers });
  }

  headers.set('Content-Type', 'application/json; charset=utf-8');
  return new Response(body, { status: options.status ?? 200, headers });
}

function parseConfiguredSources(sourcesJson: string): SourceOption[] {
  let list: SourceOption[] = DEFAULT_SOURCES;
  if (sourcesJson.trim()) {
    try {
      const parsed = JSON.parse(sourcesJson);
      if (Array.isArray(parsed) && parsed.length > 0) {
        list = parsed;
      }
    } catch {
      list = DEFAULT_SOURCES;
    }
  }
  return list
    .filter((item) => item && item.id && item.name && item.enabled !== false)
    .map((item) => ({
      id: sanitizeSource(String(item.id)),
      name: String(item.name),
    }));
}

export async function handleApiRequest(
  request: Request,
  options: {
    config: AppConfig;
    storage: StorageAdapter;
    runtimeName: string;
    fetcher?: typeof fetch;
  }
): Promise<Response> {
  const { config, storage, runtimeName, fetcher } = options;

  if (request.method === 'OPTIONS') {
    const preflightHeaders = new Headers();
    if (config.corsOrigin) {
      preflightHeaders.set('Access-Control-Allow-Origin', config.corsOrigin);
      preflightHeaders.set('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
      preflightHeaders.set('Access-Control-Allow-Headers', 'Content-Type, Range');
      preflightHeaders.set('Access-Control-Max-Age', '86400');
    }
    return new Response(null, { status: 204, headers: preflightHeaders });
  }

  const params = await parseRequestParams(request);
  const types = params.types || '';
  const source = sanitizeSource(params.source || 'netease');
  const callback = params.callback || '';
  const reqUrl = new URL(request.url);
  const isHttpsReq =
    reqUrl.protocol === 'https:' ||
    (request.headers.get('x-forwarded-proto') || '').toLowerCase() === 'https';

  const noHttps =
    source === 'kugou' ||
    source === 'tencent' ||
    source === 'kuwo' ||
    (source === 'bilibili' && !isHttpsReq);

  const jsonResp = (payload: unknown, overrideNoHttps?: boolean, status = 200) =>
    buildJsonResponse(typeof payload === 'string' ? payload : JSON.stringify(payload), {
      corsOrigin: config.corsOrigin,
      forceHttps: config.forceHttps,
      enableJsonp: config.enableJsonp,
      noHttps: overrideNoHttps ?? noHttps,
      callback,
      status,
      storageBackend: storage.backendName,
    });

  const engine = new MusicEngine(config, storage, fetcher);

  switch (types) {
    case 'sources': {
      return jsonResp({ success: true, sources: parseConfiguredSources(config.sourcesJson) });
    }

    case 'auth': {
      const input = params.password || '';
      if (!config.password) {
        return jsonResp({ success: false, message: '未配置服务端密码' });
      }
      const ok = timingSafeEqual(config.password, input);
      return jsonResp(ok ? { success: true } : { success: false, message: '密码错误' });
    }

    case 'bili_stream': {
      const id = params.id || '';
      const isDownload = params.download === '1';
      const filename = isDownload ? params.filename || `${id}.m4a` : undefined;
      const streamResp = await engine.streamBilibiliAudio(id, request, filename);
      if (!config.corsOrigin) return streamResp;
      const headers = new Headers(streamResp.headers);
      headers.set('Access-Control-Allow-Origin', config.corsOrigin);
      return new Response(streamResp.body, { status: streamResp.status, headers });
    }

    case 'url': {
      const id = params.id || '';
      const br = Math.max(64, Math.min(999, Number.parseInt(params.br || '320', 10) || 320));
      const data = await engine.url(source, id, br);
      return jsonResp(data);
    }

    case 'pic': {
      const id = params.id || '';
      const data = await engine.pic(source, id);
      return jsonResp(data);
    }

    case 'lyric': {
      const id = params.id || '';
      const songName = params.name || '';
      const songArtist = params.artist || '';
      const bypassCache = Boolean(params._t) || params.nocache === '1';
      const cacheKey = `mkplayer:cache:lyric:${source}:${md5Hex(`${id}|${songName}|${songArtist}`)}`;
      if (!bypassCache && config.cacheTtlSeconds > 0) {
        const cached = await storage.getJson<{ lyric: string; tlyric: string }>(cacheKey);
        if (cached && cached.lyric) {
          return jsonResp(cached);
        }
      }
      const data = await engine.lyric(source, id, songName, songArtist);
      if (config.cacheTtlSeconds > 0 && data.lyric) {
        await storage.putJson(cacheKey, data, config.cacheTtlSeconds).catch(() => {});
      }
      return jsonResp(data);
    }

    case 'userlist': {
      const uid = params.uid || '';
      const cacheKey = `mkplayer:cache:userlist:${md5Hex(uid)}`;
      if (config.cacheTtlSeconds > 0) {
        const cached = await storage.getJson<string>(cacheKey);
        if (cached) return jsonResp(cached);
      }
      const raw = await engine.userlist(uid);
      try {
        if (config.cacheTtlSeconds > 0 && JSON.parse(raw)?.playlist) {
          await storage.putJson(cacheKey, raw, config.cacheTtlSeconds).catch(() => {});
        }
      } catch {
        // ignore invalid json cache write
      }
      return jsonResp(raw);
    }

    case 'playlist': {
      const id = params.id || '';
      const cacheKey = `mkplayer:cache:playlist:${source}:${md5Hex(id)}`;
      if (config.cacheTtlSeconds > 0) {
        const cached = await storage.getJson<string>(cacheKey);
        if (cached) return jsonResp(cached);
      }
      const raw = await engine.playlist(id);
      try {
        if (config.cacheTtlSeconds > 0 && JSON.parse(raw)?.playlist?.tracks) {
          await storage.putJson(cacheKey, raw, config.cacheTtlSeconds).catch(() => {});
        }
      } catch {
        // ignore
      }
      return jsonResp(raw);
    }

    case 'search': {
      const keyword = params.name || '';
      const limit = Math.max(1, Math.min(100, Number.parseInt(params.count || '20', 10) || 20));
      const pages = Math.max(1, Number.parseInt(params.pages || '1', 10) || 1);
      const filterVip = (params.filter_vip ?? 'true') === 'true';
      const filterJunk = (params.filter_junk ?? 'true') !== 'false';

      if (source === 'all') {
        if (pages > 1 || !keyword) {
          return jsonResp([]);
        }
        const excludeSource = params.exclude_source ? sanitizeSource(params.exclude_source) : '';
        const perSource = Math.max(1, Math.min(5, Number.parseInt(params.per_source || '3', 10) || 3));
        const targetName = params.target_name || '';
        const targetArtist = params.target_artist || '';
        const aggKey = `mkplayer:cache:all_search:${md5Hex(
          `${keyword}|${perSource}|${filterVip}|${filterJunk}|${excludeSource}|${targetName}|${targetArtist}`
        )}`;
        if (config.cacheTtlSeconds > 0) {
          const cached = await storage.getJson<unknown[]>(aggKey);
          if (Array.isArray(cached) && cached.length > 0) {
            return jsonResp(cached);
          }
        }
        const merged = await engine.aggregateSearch({
          keyword,
          perSource,
          filterVip,
          filterJunk,
          excludeSource,
          targetName,
          targetArtist,
        });
        if (config.cacheTtlSeconds > 0 && merged.length > 0) {
          await storage.putJson(aggKey, merged, config.cacheTtlSeconds).catch(() => {});
        }
        return jsonResp(merged);
      }

      const searchKey = `mkplayer:cache:search:${source}:${md5Hex(keyword)}:${pages}:${limit}`;
      let list = config.cacheTtlSeconds > 0 ? await storage.getJson<any[]>(searchKey) : null;
      if (!Array.isArray(list)) {
        list = await engine.search(source, keyword, pages, limit);
        if (config.cacheTtlSeconds > 0 && list.length > 0) {
          await storage.putJson(searchKey, list, config.cacheTtlSeconds).catch(() => {});
        }
      }
      const output = filterVip ? filterVipSongs(list) : list;
      return jsonResp(output);
    }

    case 'comments': {
      const id = params.id || '';
      const limit = Math.max(1, Math.min(100, Number.parseInt(params.count || '50', 10) || 50));
      const pages = Math.max(1, Number.parseInt(params.pages || '1', 10) || 1);
      const cacheKey = `mkplayer:cache:comments:${source}:${md5Hex(id)}:${pages}:${limit}`;
      if (config.cacheTtlSeconds > 0) {
        const cached = await storage.getJson<unknown>(cacheKey);
        if (cached) return jsonResp(cached);
      }
      const data = await engine.comments(source, id, pages, limit);
      if (config.cacheTtlSeconds > 0 && (data.hot_comment.length > 0 || data.comment.length > 0)) {
        await storage.putJson(cacheKey, data, config.cacheTtlSeconds).catch(() => {});
      }
      return jsonResp(data);
    }

    case 'download': {
      const rawUrl = (params.url || '').trim();
      const name = (params.name || '').trim();
      const artist = (params.artist || '').trim();
      if (!rawUrl) {
        return jsonResp({ code: 0, url: '', msg: '歌曲url有误' }, true);
      }
      if (!name) {
        return jsonResp({ code: 0, url: '', msg: '歌曲名称有误' }, true);
      }
      // B 站音轨通过当前边缘节点的流式下载链接直出（无需本地磁盘暂存）
      if (rawUrl.includes('types=bili_stream')) {
        try {
          const parsed = new URL(rawUrl, reqUrl.origin);
          const bvid = parsed.searchParams.get('id') || '';
          const resolved = bvid ? await engine.resolveBilibiliAudioUrl(bvid) : '';
          if (!resolved) {
            return jsonResp({ code: 0, url: '', msg: 'B站音轨解析失败' }, true);
          }
          const safeFile = `${name}${artist ? ' - ' + artist : ''}.m4a`;
          const effectiveOrigin = `${isHttpsReq ? 'https' : reqUrl.protocol.replace(/:$/, '')}://${reqUrl.host}`;
          const dlUrl = `${effectiveOrigin}/api.php?types=bili_stream&id=${encodeURIComponent(bvid)}&download=1&filename=${encodeURIComponent(safeFile)}`;
          return jsonResp({ code: 1, url: dlUrl, msg: '歌曲url获取成功' }, true);
        } catch {
          return jsonResp({ code: 0, url: '', msg: 'B站音轨解析失败' }, true);
        }
      }
      if (!isPublicHttpUrl(rawUrl)) {
        return jsonResp({ code: 0, url: '', msg: '非法的歌曲下载地址' }, true);
      }
      // Serverless 无临时磁盘，直接返回已校验的公网音频直链供客户端下载
      return jsonResp({ code: 1, url: rawUrl, msg: '歌曲url获取成功' }, true);
    }

    case 'cache': {
      return jsonResp({
        code: 1,
        msg: 'Edge 运行时使用 KV/D1 TTL 自动管理缓存，无需手动清理文件',
        runtime: runtimeName,
        storage: storage.backendName,
      });
    }

    case 'collections': {
      const result = await handleCollectionsAction(params, storage);
      return jsonResp(result, true);
    }

    case 'health': {
      return jsonResp({
        ok: true,
        runtime: runtimeName,
        storage: storage.backendName,
      });
    }

    default: {
      return new Response(
        `<!doctype html><html><head><meta charset="utf-8"><title>MKOnlinePlayer Edge API</title></head><body><h2>MKOnlinePlayer Serverless API</h2><p>Runtime: ${runtimeName} | Storage: ${storage.backendName}</p></body></html>`,
        { status: 200, headers: { 'Content-Type': 'text/html; charset=utf-8' } }
      );
    }
  }
}

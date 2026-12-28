import { handleApiRequest, resolveConfig } from './core/router';
import { createEdgeOneStorage, type EdgeOneContext } from './storage';

function readEnvStrings(context: EdgeOneContext): Record<string, string | undefined> {
  const out: Record<string, string | undefined> = {};
  const keys = [
    'MKPLAYER_PASSWORD',
    'NETEASE_COOKIE',
    'GD_MUSIC_API',
    'MUSIC_SOURCES',
    'FORCE_HTTPS',
    'ENABLE_JSONP',
    'CORS_ORIGIN',
    'CACHE_TTL_SECONDS',
  ];
  const ctxEnv = context?.env ?? {};
  const g = globalThis as Record<string, unknown>;
  for (const k of keys) {
    const v = ctxEnv[k] ?? g[k];
    if (typeof v === 'string') {
      out[k] = v;
    } else if (typeof v === 'number' || typeof v === 'boolean') {
      out[k] = String(v);
    }
  }
  return out;
}

export async function handleEdgeOneApi(
  context: EdgeOneContext,
  fetcher?: typeof fetch
): Promise<Response> {
  // EdgeOne KV 无原生 TTL 自动淘汰，默认关闭短时查询 KV 缓存（设为 0），仅持久化收藏；可显式配置 CACHE_TTL_SECONDS 开启
  const config = resolveConfig(readEnvStrings(context), { cacheTtlSeconds: 0 });
  const storage = createEdgeOneStorage(context);
  return handleApiRequest(context.request, {
    config,
    storage,
    runtimeName: 'tencent-edgeone',
    fetcher,
  });
}

export async function handleEdgeOneDefault(
  context: EdgeOneContext,
  fetcher?: typeof fetch
): Promise<Response> {
  const pathname = new URL(context.request.url).pathname;
  if (pathname === '/api.php' || pathname === '/api' || pathname === '/api/') {
    return handleEdgeOneApi(context, fetcher);
  }
  return new Response('Not Found', {
    status: 404,
    headers: { 'Content-Type': 'text/plain; charset=utf-8' },
  });
}

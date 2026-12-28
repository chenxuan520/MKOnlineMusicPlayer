import { handleApiRequest, resolveConfig } from './core/router';
import { createCloudflareStorage, type CloudflareEnv } from './storage';

export { handleApiRequest, resolveConfig } from './core/router';
export { createCloudflareStorage } from './storage';

export default {
  async fetch(request: Request, env: CloudflareEnv): Promise<Response> {
    const url = new URL(request.url);
    const pathname = url.pathname;

    if (pathname === '/api.php' || pathname === '/api' || pathname === '/api/') {
      const config = resolveConfig({
        MKPLAYER_PASSWORD: env.MKPLAYER_PASSWORD,
        NETEASE_COOKIE: env.NETEASE_COOKIE,
        GD_MUSIC_API: env.GD_MUSIC_API,
        MUSIC_SOURCES: env.MUSIC_SOURCES,
        FORCE_HTTPS: env.FORCE_HTTPS,
        ENABLE_JSONP: env.ENABLE_JSONP,
        CORS_ORIGIN: env.CORS_ORIGIN,
        CACHE_TTL_SECONDS: env.CACHE_TTL_SECONDS,
      });
      const storage = createCloudflareStorage(env);
      return handleApiRequest(request, {
        config,
        storage,
        runtimeName: 'cloudflare-workers',
      });
    }

    if (env.ASSETS) {
      return env.ASSETS.fetch(request);
    }

    return new Response('Not Found', { status: 404 });
  },
};

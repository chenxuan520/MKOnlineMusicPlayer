import { base64ToUtf8, encryptNeteaseWeapi, md5Hex, neteaseEncryptId } from './crypto';
import { scoreCandidate } from './matcher';
import {
  DEFAULT_GD_API,
  DESKTOP_UA,
  type AppConfig,
  type CommentEntry,
  type CommentsResult,
  type SongLyricResult,
  type SongPicResult,
  type SongSearchItem,
  type SongUrlResult,
  type StorageAdapter,
} from './types';

const DEFAULT_NETEASE_COOKIE =
  'appver=8.2.30; os=iPhone OS; osver=15.0; EVNSM=1.0.0; buildver=2206; channel=distribution; machineid=iPhone13.3';
const DEFAULT_TENCENT_COOKIE =
  'pgv_pvi=22038528; pgv_si=s3156287488; pgv_pvid=5535248600; yplayer_open=1; ts_last=y.qq.com/portal/player.html; ts_uid=4847550686; yq_index=0; qqmusic_fromtag=66; player_exist=1';

const BVID_REGEX = /^BV[0-9A-Za-z]{10}$/;
const DIGITS_REGEX = /^\d+$/;
const AUDIUS_ID_REGEX = /^[0-9A-Za-z_-]+$/;
const RANGE_REGEX = /^bytes=(\d+-\d*|-\d+)$/;
const BILI_CDN_SUFFIXES = ['.bilivideo.com', '.bilivideo.cn', '.bilivideo.net', '.hdslb.com'];

// 进程内热缓存，减少 B 站拖拽播放与并发重复请求对 KV 的读取压力
const biliUrlMemoryCache = new Map<string, { url: string; expiresAt: number }>();

export function randomChinaIp(): string {
  const min = 1884815360;
  const max = 1884890112;
  const v = Math.floor(Math.random() * (max - min)) + min;
  return `${(v >>> 24) & 0xff}.${(v >>> 16) & 0xff}.${(v >>> 8) & 0xff}.${v & 0xff}`;
}

export function sanitizeHeaderValue(raw: string): string {
  return (raw || '')
    .trim()
    .replace(/[\r\n]+/g, '; ')
    .replace(/[^\t\x20-\x7e]/g, '')
    .trim();
}

export function upgradeHttps(url: string): string {
  const u = (url || '').trim();
  if (!u) return '';
  if (u.startsWith('//')) return 'https:' + u;
  if (/^http:\/\//i.test(u)) {
    try {
      const host = new URL(u).hostname.toLowerCase();
      if (host === 'localhost' || host === '127.0.0.1' || host === '::1') return u;
    } catch {
      return u;
    }
    return 'https://' + u.slice(7);
  }
  return u;
}

export function decodeHtmlEntities(raw: string): string {
  let s = (raw || '')
    .replace(/<[^>]+>/g, '')
    .replace(/\\\\u0026/g, '&')
    .replace(/\\u0026/g, '&')
    .replace(/\\\//g, '/')
    .replace(/&nbsp;/gi, ' ')
    .replace(/&amp;/gi, '&')
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&quot;/gi, '"')
    .replace(/&apos;|&#39;|&#x27;/gi, "'")
    .replace(/\u00a0/g, ' ');
  s = s.replace(/&#(\d+);/g, (_m, dec) => {
    const cp = Number.parseInt(dec, 10);
    return Number.isFinite(cp) && cp >= 32 && cp <= 0x10ffff ? String.fromCodePoint(cp) : '';
  });
  s = s.replace(/&#x([0-9a-f]+);/gi, (_m, hex) => {
    const cp = Number.parseInt(hex, 16);
    return Number.isFinite(cp) && cp >= 32 && cp <= 0x10ffff ? String.fromCodePoint(cp) : '';
  });
  return s.replace(/\s+/g, ' ').trim();
}

/** 解码歌词 HTML 实体并剔除 UTF-8 BOM，同时保留换行结构。 */
export function cleanLyricText(raw: string): string {
  let s = (raw || '').replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  s = s
    .replace(/&nbsp;/gi, ' ')
    .replace(/&amp;/gi, '&')
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&quot;/gi, '"')
    .replace(/&apos;|&#39;|&#x27;/gi, "'")
    .replace(/\u00a0/g, ' ');
  s = s.replace(/&#(\d+);/g, (_m, dec) => {
    const cp = Number.parseInt(dec, 10);
    return Number.isFinite(cp) && cp >= 10 && cp <= 0x10ffff ? String.fromCodePoint(cp) : '';
  });
  s = s.replace(/&#x([0-9a-f]+);/gi, (_m, hex) => {
    const cp = Number.parseInt(hex, 16);
    return Number.isFinite(cp) && cp >= 10 && cp <= 0x10ffff ? String.fromCodePoint(cp) : '';
  });
  return s.trim();
}

export function hasLrcTimestamps(lrc: string): boolean {
  return /\[\d{1,3}:\d{1,2}(?:[.:]\d+)?\]/.test(lrc || '');
}

/** 将酷我单引号伪 JSON 安全转为标准双引号 JSON，兼容歌名中的英文撇号与非法反斜杠转义（如 \&）。 */
export function kuwoSingleQuotedToJson(raw: string): string {
  let out = '';
  let inStr = false;
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (inStr) {
      if (ch === '\\' && i + 1 < raw.length) {
        const next = raw[i + 1];
        if (next === "'") {
          out += "'";
        } else if (
          next === '"' ||
          next === '\\' ||
          next === '/' ||
          next === 'b' ||
          next === 'f' ||
          next === 'n' ||
          next === 'r' ||
          next === 't' ||
          (next === 'u' && /^[0-9a-fA-F]{4}/.test(raw.slice(i + 2, i + 6)))
        ) {
          out += '\\' + next;
        } else {
          out += '\\\\' + next;
        }
        i++;
        continue;
      }
      if (ch === "'") {
        let j = i + 1;
        while (j < raw.length && /\s/.test(raw[j])) j++;
        const nextCh = j < raw.length ? raw[j] : '';
        if (nextCh === '' || nextCh === ',' || nextCh === ':' || nextCh === '}' || nextCh === ']') {
          inStr = false;
          out += '"';
        } else {
          out += "'";
        }
      } else if (ch === '"') {
        out += '\\"';
      } else if (ch.charCodeAt(0) < 0x20) {
        out += ' ';
      } else {
        out += ch;
      }
    } else {
      if (ch === "'") {
        inStr = true;
        out += '"';
      } else {
        out += ch;
      }
    }
  }
  return out;
}

export function parseTitleAndArtistForLyric(source: string, name: string, artist = ''): [string, string] {
  const rawName = (name || '').trim();
  const rawArtist = (artist || '').trim();
  let effectiveArtist = source === 'bilibili' ? '' : rawArtist;
  let cleanName = rawName;

  const book = /《([^》]+)》/.exec(rawName);
  if (book && book[1].trim()) {
    cleanName = book[1].trim();
    if (!effectiveArtist) {
      const outside = rawName
        .replace(book[0], ' ')
        .replace(/【[^】]*】|\[[^\]]*\]|\([^)]*\)|（[^）]*）/g, ' ')
        .replace(/[｜|/\-—–]+/g, ' ')
        .replace(/(?<![a-z0-9])(hi-?res|flac|mv|4k|8k|hq|sq|official|video|audio|lyrics?|hd|hdr|1080p|60fps)(?![a-z0-9])/gi, ' ')
        .replace(/(无损音质|无损|纯享版?|完整版|歌词版?|循环歌曲|单曲循环|高清修复|修复版|动态歌词|官方)/g, ' ')
        .replace(/\s+/g, ' ')
        .trim();
      if (outside && outside.length <= 16) {
        effectiveArtist = outside;
      }
    }
    return [cleanName, effectiveArtist];
  }

  let stripped = rawName
    .replace(/【[^】]*】|\[[^\]]*\]|\([^)]*\)|（[^）]*）/g, ' ')
    .replace(/[｜|].*$/g, ' ')
    .replace(/(?<![a-z0-9])(hi-?res|flac|mv|4k|8k|hq|sq|official|video|audio|lyrics?|hd|hdr|1080p|60fps)(?![a-z0-9])/gi, ' ')
    .replace(/(无损音质|无损|纯享版?|完整版|歌词版?|循环歌曲|单曲循环|高清修复|修复版|动态歌词|官方)/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!stripped) {
    const inner = /[【\[（(]([^】\]）)]+)[】\]）)]/.exec(rawName);
    if (inner && inner[1].trim()) stripped = inner[1].trim();
  }
  if (stripped) cleanName = stripped;

  if (!effectiveArtist) {
    // 要求 ASCII 连字符 '-' 两侧至少带空白（或中文长破折号），防止把 Anti-Hero / Bye-Bye 英文复合词错拆
    const split = /^(.{1,24}?)(?:\s+-\s+|\s*[—–]\s*)(.{1,48})$/.exec(cleanName);
    if (split) {
      effectiveArtist = split[1].trim();
      cleanName = split[2].trim();
    }
  }
  return [cleanName.trim(), effectiveArtist.trim()];
}

export function cleanTitleForLyric(title: string): string {
  return parseTitleAndArtistForLyric('', title, '')[0];
}

export function formatEpoch(ts: number): string {
  if (!Number.isFinite(ts) || ts <= 0) return '';
  const ms = ts > 10_000_000_000 ? ts : ts * 1000;
  // 按 Asia/Shanghai (UTC+8) 输出与原 PHP 一致的 YYYY-MM-DD HH:mm:ss
  const d = new Date(ms + 8 * 3600 * 1000);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getUTCFullYear()}-${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())} ${pad(d.getUTCHours())}:${pad(d.getUTCMinutes())}:${pad(d.getUTCSeconds())}`;
}

export function isAllowedBiliHost(url: string): boolean {
  try {
    const u = new URL(url);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return false;
    const host = u.hostname.toLowerCase();
    return BILI_CDN_SUFFIXES.some((suffix) => host.endsWith(suffix));
  } catch {
    return false;
  }
}

/** 仅放行公网 HTTP(S) URL，阻断回环、私有网段、链路本地、特殊 IPv6 映射与云元数据地址（防 SSRF）。 */
export function isPublicHttpUrl(rawUrl: string): boolean {
  try {
    const u = new URL(rawUrl);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return false;
    const host = u.hostname
      .toLowerCase()
      .replace(/^\[|\]$/g, '')
      .replace(/\.+$/, '');
    if (
      !host ||
      host === 'localhost' ||
      host.endsWith('.localhost') ||
      host.endsWith('.local') ||
      host.endsWith('.internal')
    ) {
      return false;
    }
    // IPv4 字面量检查
    const ipv4 = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(host);
    if (ipv4) {
      const [a, b, c, d] = ipv4.slice(1).map((x) => Number.parseInt(x, 10));
      if ([a, b, c, d].some((n) => n < 0 || n > 255)) return false;
      if (a === 0 || a === 10 || a === 127) return false;
      if (a === 169 && b === 254) return false; // 链路本地 & 云元数据
      if (a === 172 && b >= 16 && b <= 31) return false;
      if (a === 192 && b === 168) return false;
      if (a === 100 && b >= 64 && b <= 127) return false; // CGNAT
      if (a >= 224) return false; // 多播与保留段
      return true;
    }
    // IPv6 字面量检查：阻断未指定/回环/IPv4兼容/IPv4映射/NAT64/6to4/ULA/链路本地/站点本地
    if (host.includes(':')) {
      if (
        host === '::' ||
        host === '::1' ||
        host.startsWith('::') ||
        host.startsWith('0:') ||
        host.startsWith('64:ff9b:') ||
        host.startsWith('2002:') ||
        host.startsWith('fc') ||
        host.startsWith('fd') ||
        /^fe[89ab]/i.test(host) ||
        /^fe[cdef]/i.test(host) ||
        host.startsWith('ff')
      ) {
        return false;
      }
    }
    return true;
  } catch {
    return false;
  }
}

function isPreferredKugouHost(url: string): boolean {
  try {
    const host = new URL(url).hostname.toLowerCase();
    return host.endsWith('.kugou.com') && !host.endsWith('.tx.kugou.com');
  } catch {
    return false;
  }
}

export function filterVipSongs(songs: SongSearchItem[]): SongSearchItem[] {
  return songs.filter((song) => {
    switch (song.source) {
      case 'netease':
        return song.fee !== undefined ? song.fee !== 1 && song.fee !== 4 : true;
      case 'tencent': {
        const pay = song.pay as Record<string, unknown> | undefined;
        if (pay && pay.pay_play !== undefined) return Number(pay.pay_play) !== 1;
        if (pay && pay.payplay !== undefined) return Number(pay.payplay) !== 1;
        return true;
      }
      case 'kugou':
        return song.privilege === undefined || Number(song.privilege) === 0;
      default:
        return true;
    }
  });
}

export class MusicEngine {
  private readonly gdApiUrl: string;
  private readonly neteaseCookie: string;
  private readonly cacheTtlSeconds: number;
  private readonly storage?: StorageAdapter;
  private readonly fetcher: typeof fetch;

  constructor(config: AppConfig, storage?: StorageAdapter, fetcher?: typeof fetch) {
    this.gdApiUrl = (config.gdMusicApi || '').trim() || DEFAULT_GD_API;
    this.neteaseCookie = sanitizeHeaderValue(config.neteaseCookie || '');
    this.cacheTtlSeconds = config.cacheTtlSeconds;
    this.storage = storage;
    this.fetcher = fetcher ?? ((input, init) => fetch(input, init));
  }

  private async httpText(
    url: string,
    init: { method?: string; headers?: Record<string, string>; body?: string; timeoutMs?: number } = {}
  ): Promise<{ status: number; text: string }> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), init.timeoutMs ?? 12_000);
    try {
      const resp = await this.fetcher(url, {
        method: init.method ?? 'GET',
        headers: {
          'User-Agent': DESKTOP_UA,
          ...(init.headers ?? {}),
        },
        body: init.body,
        signal: controller.signal,
      });
      const text = await resp.text();
      return { status: resp.status, text };
    } catch {
      return { status: 0, text: '' };
    } finally {
      clearTimeout(timer);
    }
  }

  private neteaseHeaders(): Record<string, string> {
    return {
      Referer: 'https://music.163.com/',
      Cookie: this.neteaseCookie || DEFAULT_NETEASE_COOKIE,
      'User-Agent':
        'Mozilla/5.0 (iPhone; CPU iPhone OS 15_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 CloudMusic/0.1.1 NeteaseMusic/8.2.30',
      'X-Real-IP': randomChinaIp(),
      Accept: '*/*',
      'Accept-Language': 'zh-CN,zh;q=0.8,gl;q=0.6,zh-TW;q=0.4',
      'Content-Type': 'application/x-www-form-urlencoded',
    };
  }

  private async neteaseWeapi(apiUrl: string, payload: Record<string, unknown>): Promise<any> {
    const { params, encSecKey } = await encryptNeteaseWeapi(payload);
    const body = new URLSearchParams({ params, encSecKey }).toString();
    const weapiUrl = apiUrl.replace('/api/', '/weapi/');
    const res = await this.httpText(weapiUrl, {
      method: 'POST',
      headers: this.neteaseHeaders(),
      body,
      timeoutMs: 12_000,
    });
    if (res.status !== 200 || !res.text) return null;
    try {
      return JSON.parse(res.text);
    } catch {
      return null;
    }
  }

  // ---------- 统一搜索 ----------

  async search(source: string, keyword: string, page = 1, limit = 20): Promise<SongSearchItem[]> {
    const p = Math.max(1, page);
    const maxLimit = source === 'netease' || source === 'kugou' ? 100 : 50;
    const l = Math.max(1, Math.min(maxLimit, limit));
    switch (source) {
      case 'netease':
        return this.searchNetease(keyword, p, l);
      case 'tencent':
        return this.searchTencent(keyword, p, l);
      case 'kugou':
        return this.searchKugou(keyword, p, l);
      case 'joox':
        return this.searchGd('joox', 'joox', keyword, p, l);
      case 'gd_netease':
        return this.searchGd('netease', 'gd_netease', keyword, p, l);
      case 'kuwo':
        return this.searchKuwo(keyword, p, l);
      case 'bilibili':
        return this.searchBilibili(keyword, p, l);
      case 'audius':
        return this.searchAudius(keyword, p, l);
      default:
        return [];
    }
  }

  /** 聚合搜索：并发检索主流音源，按反 DJ/Live/变速打分取每源 Top N 后轮询交错合并。 */
  async aggregateSearch(options: {
    keyword: string;
    perSource?: number;
    filterVip?: boolean;
    filterJunk?: boolean;
    excludeSource?: string;
    targetName?: string;
    targetArtist?: string;
  }): Promise<SongSearchItem[]> {
    const perSource = Math.max(1, Math.min(5, options.perSource ?? 3));
    const filterVip = options.filterVip ?? true;
    const filterJunk = options.filterJunk ?? true;
    const exclude = (options.excludeSource || '').trim();
    const scoreTargetName = (options.targetName || '').trim() || options.keyword;
    const scoreTargetArtist = options.targetArtist || '';

    const sources = ['joox', 'netease', 'bilibili', 'kugou', 'kuwo'];
    if (/^[\x20-\x7e]+$/.test(options.keyword)) {
      sources.push('audius');
    }
    const activeSources = exclude ? sources.filter((s) => s !== exclude) : sources;

    // 边缘环境下并发拉取所有音源，总耗时仅等于最慢单个上游而非累加
    const settled = await Promise.allSettled(
      activeSources.map(async (src) => {
        const limit = src === 'netease' || src === 'kugou' ? 10 : 8;
        let items = await this.search(src, options.keyword, 1, limit);
        if (filterVip) {
          items = filterVipSongs(items);
        }
        const scored = items.map((song, idx) => ({
          song,
          score: scoreCandidate(song, scoreTargetName, scoreTargetArtist, filterJunk),
          idx,
        }));
        scored.sort((a, b) => (b.score !== a.score ? b.score - a.score : a.idx - b.idx));
        return scored.slice(0, perSource).map((x) => x.song);
      })
    );

    const buckets: SongSearchItem[][] = [];
    for (const r of settled) {
      if (r.status === 'fulfilled' && r.value.length > 0) {
        buckets.push(r.value);
      }
    }

    const merged: SongSearchItem[] = [];
    const seen = new Set<string>();
    for (let round = 0; round < perSource; round++) {
      for (const bucket of buckets) {
        const song = bucket[round];
        if (!song) continue;
        const key = `${song.source}:${song.id}`;
        if (key === ':' || seen.has(key)) continue;
        seen.add(key);
        merged.push(song);
      }
    }
    return merged;
  }

  // ---------- 统一播放链接 ----------

  async url(source: string, id: string, br = 320): Promise<SongUrlResult> {
    switch (source) {
      case 'netease':
        return this.urlNetease(id, br);
      case 'tencent':
        return this.urlTencent(id, br);
      case 'kugou':
        return this.urlKugou(id, br);
      case 'joox':
        return this.urlGd('joox', id, br);
      case 'gd_netease':
        return this.urlGd('netease', id, br);
      case 'kuwo':
        return this.urlKuwo(id);
      case 'bilibili':
        return this.urlBilibili(id);
      case 'audius':
        return this.urlAudius(id);
      default:
        return { url: '', size: 0, br: -1 };
    }
  }

  // ---------- 统一封面 ----------

  async pic(source: string, picId: string): Promise<SongPicResult> {
    const clean = (picId || '').trim();
    if (!clean) return { url: '' };
    switch (source) {
      case 'netease':
        return {
          url: `https://p3.music.126.net/${neteaseEncryptId(clean)}/${clean}.jpg?param=300y300`,
        };
      case 'tencent':
        return {
          url: `https://y.gtimg.cn/music/photo_new/T002R300x300M000${clean}.jpg?max_age=2592000`,
        };
      case 'kugou':
        return { url: await this.picKugou(clean) };
      case 'joox':
        return {
          url: /^https?:\/\//i.test(clean)
            ? upgradeHttps(clean)
            : `https://image.joox.com/JOOXcover/0/${encodeURIComponent(clean)}/300`,
        };
      case 'gd_netease':
        if (DIGITS_REGEX.test(clean)) {
          return {
            url: `https://p3.music.126.net/${neteaseEncryptId(clean)}/${clean}.jpg?param=300y300`,
          };
        }
        return this.picGd('netease', clean);
      case 'kuwo':
        return { url: await this.picKuwo(clean) };
      case 'bilibili':
        return { url: await this.picBilibili(clean) };
      case 'audius':
        return { url: await this.picAudius(clean) };
      default:
        return { url: '' };
    }
  }

  // ---------- 统一歌词（三级兜底：原源 → 网易云免费歌词 → LRCLIB） ----------

  async lyric(source: string, id: string, name = '', artist = ''): Promise<SongLyricResult> {
    let res: SongLyricResult = { lyric: '', tlyric: '' };
    switch (source) {
      case 'netease':
        res = await this.lyricNetease(id);
        break;
      case 'tencent':
        res = await this.lyricTencent(id);
        break;
      case 'kugou':
        res = await this.lyricKugou(id);
        break;
      case 'joox':
        res = await this.lyricGd('joox', id);
        break;
      case 'gd_netease':
        res = await this.lyricGd('netease', id);
        break;
      case 'kuwo':
        res = await this.lyricKuwo(id);
        break;
      case 'bilibili':
      case 'audius':
        break;
    }
    res = {
      lyric: cleanLyricText(res.lyric),
      tlyric: cleanLyricText(res.tlyric),
    };
    if (!hasLrcTimestamps(res.lyric) && name.trim()) {
      const fb = await this.lyricFallbackChain(source, name, artist);
      if (fb.lyric && (hasLrcTimestamps(fb.lyric) || !res.lyric)) {
        res = fb;
      }
    }
    return res;
  }

  // ---------- 评论 / 歌单 / 用户列表 ----------

  async comments(source: string, id: string, page = 1, limit = 50): Promise<CommentsResult> {
    const p = Math.max(1, page);
    const l = Math.max(1, Math.min(100, limit));
    switch (source) {
      case 'netease':
      case 'gd_netease':
        return this.commentsNetease(id, p, l);
      case 'tencent':
        return this.commentsTencent(id, p, l);
      case 'kugou':
        return this.commentsKugou(id, p, l);
      default:
        return { hot_comment: [], comment: [] };
    }
  }

  async playlist(id: string): Promise<string> {
    const data = await this.neteaseWeapi('https://music.163.com/api/v6/playlist/detail', {
      s: '0',
      id,
      n: '1000',
      t: '0',
    });
    return data ? JSON.stringify(data) : '{}';
  }

  async userlist(uid: string): Promise<string> {
    if (!DIGITS_REGEX.test((uid || '').trim())) {
      return JSON.stringify({ code: 400, playlist: [] });
    }
    const url = `https://music.163.com/api/user/playlist/?offset=0&limit=1001&uid=${encodeURIComponent(uid.trim())}`;
    const res = await this.httpText(url, {
      headers: {
        Referer: 'https://music.163.com/',
        Cookie: this.neteaseCookie || DEFAULT_NETEASE_COOKIE,
        'X-Real-IP': randomChinaIp(),
      },
      timeoutMs: 10_000,
    });
    if (res.status !== 200 || !res.text) return JSON.stringify({ code: 500, playlist: [] });
    try {
      const parsed = JSON.parse(res.text);
      return JSON.stringify(parsed);
    } catch {
      return JSON.stringify({ code: 500, playlist: [] });
    }
  }

  // ---------- 1. 网易云 ----------

  private async searchNetease(keyword: string, page: number, limit: number): Promise<SongSearchItem[]> {
    const data = await this.neteaseWeapi('https://music.163.com/api/cloudsearch/pc', {
      s: keyword,
      type: 1,
      limit,
      total: 'true',
      offset: (page - 1) * limit,
    });
    const songs = data?.result?.songs;
    if (!Array.isArray(songs)) return [];
    const out: SongSearchItem[] = [];
    for (const s of songs) {
      if (!s || !s.id) continue;
      const sid = String(s.id);
      const al = s.al || {};
      const picUrl = upgradeHttps(String(al.picUrl || ''));
      const picIdMatch = /\/(\d+)\./.exec(picUrl);
      const picId = picIdMatch?.[1] || String(al.pic_str || al.pic || '');
      const artists = Array.isArray(s.ar)
        ? s.ar.map((a: any) => String(a?.name || '').trim()).filter(Boolean)
        : [];
      out.push({
        id: sid,
        name: String(s.name || ''),
        artist: artists,
        album: String(al.name || ''),
        pic_id: picId,
        url_id: sid,
        lyric_id: sid,
        source: 'netease',
        pic: picUrl ? `${picUrl}?param=300y300` : '',
        fee: typeof s.fee === 'number' ? s.fee : Number(s.fee ?? 0),
      });
    }
    return out;
  }

  private async urlNetease(id: string, br: number): Promise<SongUrlResult> {
    const data = await this.neteaseWeapi('https://music.163.com/api/song/enhance/player/url', {
      ids: [id],
      br: br * 1000,
    });
    const item = data?.data?.[0];
    if (!item) return { url: '', size: 0, br: -1 };
    const url = upgradeHttps(String(item.uf?.url || item.url || ''));
    if (!url) return { url: '', size: 0, br: -1 };
    return {
      url,
      size: Number(item.size || 0),
      br: Math.round(Number(item.br || br * 1000) / 1000),
    };
  }

  private async lyricNetease(id: string): Promise<SongLyricResult> {
    const data = await this.neteaseWeapi('https://music.163.com/api/song/lyric', {
      id,
      os: 'linux',
      lv: -1,
      kv: -1,
      tv: -1,
    });
    return {
      lyric: String(data?.lrc?.lyric || ''),
      tlyric: String(data?.tlyric?.lyric || ''),
    };
  }

  private async commentsNetease(id: string, page: number, limit: number): Promise<CommentsResult> {
    const cleanId = (id || '').trim();
    if (!DIGITS_REGEX.test(cleanId)) return { hot_comment: [], comment: [] };
    const data = await this.neteaseWeapi(`https://music.163.com/weapi/v1/resource/comments/R_SO_4_${cleanId}`, {
      rid: `R_SO_4_${cleanId}`,
      offset: (page - 1) * limit,
      total: 'true',
      limit,
    });
    const mapList = (arr: any): CommentEntry[] =>
      Array.isArray(arr)
        ? arr.map((c: any) => ({
            id: c?.commentId ?? '',
            user: {
              id: c?.user?.userId ?? null,
              name: String(c?.user?.nickname || ''),
              avatar: upgradeHttps(String(c?.user?.avatarUrl || '')),
            },
            time: formatEpoch(Number(c?.time || 0)),
            content: String(c?.content || ''),
            source: 'netease',
          }))
        : [];
    return {
      hot_comment: mapList(data?.hotComments),
      comment: mapList(data?.comments),
    };
  }

  // ---------- 2. QQ 音乐 (tencent) ----------

  private async searchTencent(keyword: string, page: number, limit: number): Promise<SongSearchItem[]> {
    const payload = JSON.stringify({
      req_1: {
        method: 'DoSearchForQQMusicDesktop',
        module: 'music.search.SearchCgiService',
        param: {
          num_per_page: limit,
          page_num: page,
          query: keyword,
          search_type: 0,
        },
      },
    });
    const res = await this.httpText('https://u.y.qq.com/cgi-bin/musicu.fcg', {
      method: 'POST',
      headers: {
        Referer: 'https://y.qq.com/',
        'Content-Type': 'application/json',
      },
      body: payload,
      timeoutMs: 12_000,
    });
    if (res.status !== 200 || !res.text) {
      return this.searchTencentVkeysFallback(keyword, page, limit);
    }
    let list: any[] = [];
    try {
      const parsed = JSON.parse(res.text);
      list = parsed?.req_1?.data?.body?.song?.list ?? [];
    } catch {
      list = [];
    }
    if (!Array.isArray(list) || list.length === 0) {
      return this.searchTencentVkeysFallback(keyword, page, limit);
    }
    const out: SongSearchItem[] = [];
    for (const item of list) {
      if (!item) continue;
      const mid = String(item.mid || item.songmid || '');
      if (!mid) continue;
      const artists = Array.isArray(item.singer)
        ? item.singer.map((s: any) => String(s?.name || '').trim()).filter(Boolean)
        : [];
      const albumMid = String(item.album?.mid || item.albummid || '');
      const albumName = String(item.album?.name || item.album?.title || item.albumname || '');
      const pic = albumMid
        ? `https://y.gtimg.cn/music/photo_new/T002R300x300M000${albumMid}.jpg?max_age=2592000`
        : '';
      out.push({
        id: mid,
        name: String(item.name || item.songname || ''),
        artist: artists,
        album: albumName,
        pic_id: albumMid,
        url_id: mid,
        lyric_id: mid,
        source: 'tencent',
        pic,
        pay: item.pay && typeof item.pay === 'object' ? item.pay : {},
      });
    }
    return out;
  }

  private async searchTencentVkeysFallback(keyword: string, page: number, limit: number): Promise<SongSearchItem[]> {
    const url = `https://api.vkeys.cn/v2/music/tencent?word=${encodeURIComponent(keyword)}&num=${limit}&page=${page}`;
    const res = await this.httpText(url, { headers: { Accept: 'application/json' }, timeoutMs: 10_000 });
    if (res.status !== 200 || !res.text) return [];
    let list: any[] = [];
    try {
      list = JSON.parse(res.text)?.data ?? [];
    } catch {
      return [];
    }
    if (!Array.isArray(list)) return [];
    const out: SongSearchItem[] = [];
    for (const item of list) {
      if (!item || !item.mid) continue;
      const mid = String(item.mid);
      const cover = upgradeHttps(String(item.cover || ''));
      const albumMid = /T002R\d+x\d+M000([0-9A-Za-z]+)/.exec(cover)?.[1] ?? '';
      out.push({
        id: mid,
        name: String(item.song || ''),
        artist: item.singer ? [String(item.singer)] : [],
        album: String(item.album || ''),
        pic_id: albumMid,
        url_id: mid,
        lyric_id: mid,
        source: 'tencent',
        pic: cover,
        pay: { pay_play: item.pay === '付费' ? 1 : 0 },
      });
    }
    return out;
  }

  private async urlTencent(id: string, br: number): Promise<SongUrlResult> {
    const tHeaders = { Referer: 'https://y.qq.com/', Cookie: DEFAULT_TENCENT_COOKIE };
    const singleUrl = `https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg?songmid=${encodeURIComponent(id)}&platform=yqq&format=json`;
    const singleRes = await this.httpText(singleUrl, { headers: tHeaders, timeoutMs: 10_000 });
    if (singleRes.status !== 200 || !singleRes.text) return { url: '', size: 0, br: -1 };
    let item: any;
    try {
      item = JSON.parse(singleRes.text)?.data?.[0];
    } catch {
      return { url: '', size: 0, br: -1 };
    }
    const mid = String(item?.mid || '');
    const songType = Number(item?.type ?? 0);
    const file = item?.file;
    const mediaMid = String(file?.media_mid || '');
    if (!mid || !mediaMid) return { url: '', size: 0, br: -1 };

    const qualities = [
      { sizeKey: 'size_flac', br: 999, prefix: 'F000', ext: 'flac' },
      { sizeKey: 'size_320mp3', br: 320, prefix: 'M800', ext: 'mp3' },
      { sizeKey: 'size_192aac', br: 192, prefix: 'C600', ext: 'm4a' },
      { sizeKey: 'size_128mp3', br: 128, prefix: 'M500', ext: 'mp3' },
      { sizeKey: 'size_96aac', br: 96, prefix: 'C400', ext: 'm4a' },
      { sizeKey: 'size_48aac', br: 48, prefix: 'C200', ext: 'm4a' },
      { sizeKey: 'size_24aac', br: 24, prefix: 'C100', ext: 'm4a' },
    ];
    const guid = String(Math.floor(Math.random() * 9_000_000_000) + 1_000_000_000);
    const payload = JSON.stringify({
      req_0: {
        module: 'vkey.GetVkeyServer',
        method: 'CgiGetVkey',
        param: {
          guid,
          songmid: qualities.map(() => mid),
          filename: qualities.map((q) => `${q.prefix}${mediaMid}.${q.ext}`),
          songtype: qualities.map(() => songType),
          uin: '0',
          loginflag: 1,
          platform: '20',
        },
      },
    });
    const vkeyUrl = `https://u.y.qq.com/cgi-bin/musicu.fcg?format=json&platform=yqq.json&needNewCode=0&data=${encodeURIComponent(payload)}`;
    const vkeyRes = await this.httpText(vkeyUrl, { headers: tHeaders, timeoutMs: 10_000 });
    if (vkeyRes.status !== 200 || !vkeyRes.text) return { url: '', size: 0, br: -1 };
    try {
      const vdata = JSON.parse(vkeyRes.text)?.req_0?.data;
      const sipList: unknown[] = Array.isArray(vdata?.sip) ? vdata.sip : [];
      const sip =
        (sipList.find((s): s is string => typeof s === 'string' && s.trim().length > 0) || '').trim() ||
        'https://ws.stream.qqmusic.qq.com/';
      const infos = vdata?.midurlinfo;
      if (!Array.isArray(infos)) return { url: '', size: 0, br: -1 };
      for (let i = 0; i < qualities.length; i++) {
        const q = qualities[i];
        const sizeVal = Number(file[q.sizeKey] || 0);
        if (sizeVal > 0 && q.br <= br && infos[i]?.vkey && infos[i]?.purl) {
          const purl = String(infos[i].purl);
          const fullUrl = /^https?:\/\//i.test(purl) ? purl : sip + purl;
          return { url: fullUrl, size: sizeVal, br: q.br };
        }
      }
    } catch {
      return { url: '', size: 0, br: -1 };
    }
    return { url: '', size: 0, br: -1 };
  }

  private async lyricTencent(id: string): Promise<SongLyricResult> {
    const url = `https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=${encodeURIComponent(id)}&g_tk=5381`;
    const res = await this.httpText(url, {
      headers: { Referer: 'https://y.qq.com/', Cookie: DEFAULT_TENCENT_COOKIE },
      timeoutMs: 10_000,
    });
    if (res.status !== 200 || !res.text) return { lyric: '', tlyric: '' };
    const start = res.text.indexOf('{');
    const end = res.text.lastIndexOf('}');
    if (start < 0 || end <= start) return { lyric: '', tlyric: '' };
    try {
      const parsed = JSON.parse(res.text.slice(start, end + 1));
      return {
        lyric: cleanLyricText(base64ToUtf8(String(parsed.lyric || ''))),
        tlyric: cleanLyricText(base64ToUtf8(String(parsed.trans || ''))),
      };
    } catch {
      return { lyric: '', tlyric: '' };
    }
  }

  private async commentsTencent(id: string, page: number, limit: number): Promise<CommentsResult> {
    const tHeaders = { Referer: 'https://y.qq.com/', Cookie: DEFAULT_TENCENT_COOKIE };
    // 通过单曲元数据 API 取数字 songid（替代已下线的 y.qq.com/n/yqq/song/<id>.html data-id 解析）
    const singleUrl = `https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg?songmid=${encodeURIComponent(id)}&platform=yqq&format=json`;
    const singleRes = await this.httpText(singleUrl, { headers: tHeaders, timeoutMs: 10_000 });
    let topId = '';
    try {
      topId = String(JSON.parse(singleRes.text)?.data?.[0]?.id || '');
    } catch {
      topId = '';
    }
    if (!DIGITS_REGEX.test(topId)) return { hot_comment: [], comment: [] };
    const cUrl = `https://c.y.qq.com/base/fcgi-bin/fcg_global_comment_h5.fcg?biztype=1&topid=${encodeURIComponent(topId)}&cmd=8&pagenum=${page - 1}&pagesize=${limit}`;
    const cRes = await this.httpText(cUrl, { headers: tHeaders, timeoutMs: 10_000 });
    if (cRes.status !== 200 || !cRes.text) return { hot_comment: [], comment: [] };
    try {
      const root = JSON.parse(cRes.text);
      const parse = (arr: any): CommentEntry[] =>
        Array.isArray(arr)
          ? arr.map((c: any) => ({
              id: c?.commentid ?? '',
              user: {
                id: c?.uin ?? null,
                name: String(c?.nick || ''),
                avatar: upgradeHttps(String(c?.avatarurl || '')),
              },
              time: formatEpoch(Number(c?.time || 0)),
              content: String(c?.rootcommentcontent || ''),
              source: 'tencent',
            }))
          : [];
      return {
        hot_comment: parse(root?.hot_comment?.commentlist),
        comment: parse(root?.comment?.commentlist),
      };
    } catch {
      return { hot_comment: [], comment: [] };
    }
  }

  // ---------- 3. 酷狗 (kugou) ----------

  private kugouHeaders(): Record<string, string> {
    return {
      'User-Agent': 'IPhone-8990-searchSong',
      'UNI-UserAgent': 'iOS11.4-Phone8990-1009-0-WiFi',
    };
  }

  private async searchKugou(keyword: string, page: number, limit: number): Promise<SongSearchItem[]> {
    const qs = new URLSearchParams({
      api_ver: '1',
      area_code: '1',
      correct: '1',
      pagesize: String(limit),
      plat: '2',
      tag: '1',
      sver: '5',
      showtype: '10',
      page: String(page),
      keyword,
      version: '8990',
    });
    const res = await this.httpText(`http://mobilecdn.kugou.com/api/v3/search/song?${qs}`, {
      headers: this.kugouHeaders(),
      timeoutMs: 12_000,
    });
    if (res.status !== 200 || !res.text) return [];
    let info: any[] = [];
    try {
      info = JSON.parse(res.text)?.data?.info ?? [];
    } catch {
      return [];
    }
    if (!Array.isArray(info)) return [];
    const out: SongSearchItem[] = [];
    for (const s of info) {
      if (!s || !s.hash) continue;
      const hash = String(s.hash);
      const rawName = String(s.filename || s.fileName || '');
      const sep = rawName.indexOf(' - ');
      let artists: string[];
      let name: string;
      if (sep >= 0) {
        artists = rawName
          .slice(0, sep)
          .split('、')
          .map((x) => x.trim())
          .filter(Boolean);
        name = rawName.slice(sep + 3).trim();
      } else {
        artists = s.singername ? [String(s.singername)] : [];
        name = rawName;
      }
      out.push({
        id: hash,
        name,
        artist: artists,
        album: String(s.album_name || ''),
        pic_id: hash,
        url_id: hash,
        lyric_id: hash,
        source: 'kugou',
        pic: '',
        privilege: typeof s.privilege === 'number' ? s.privilege : Number(s.privilege ?? 0),
      });
    }
    return out;
  }

  private async urlKugou(id: string, br: number): Promise<SongUrlResult> {
    const body = JSON.stringify({
      relate: 1,
      userid: '0',
      vip: 0,
      appid: 1000,
      token: '',
      behavior: 'download',
      area_code: '1',
      clientver: '8990',
      resource: [{ id: 0, type: 'audio', hash: id }],
    });
    const privRes = await this.httpText('http://media.store.kugou.com/v1/get_res_privilege', {
      method: 'POST',
      headers: { ...this.kugouHeaders(), 'Content-Type': 'application/json' },
      body,
      timeoutMs: 10_000,
    });
    let best: SongUrlResult = { url: '', size: 0, br: -1 };
    if (privRes.status === 200 && privRes.text) {
      try {
        const goods = JSON.parse(privRes.text)?.data?.[0]?.relate_goods;
        if (Array.isArray(goods)) {
          let maxBr = 0;
          for (const vo of goods) {
            const bitrate = Number(vo?.info?.bitrate || 0);
            const hash = String(vo?.hash || '');
            if (!hash || bitrate > br || bitrate <= maxBr) continue;
            const tQs = new URLSearchParams({
              hash,
              key: md5Hex(hash + 'kgcloudv2'),
              pid: '3',
              behavior: 'play',
              cmd: '25',
              version: '8990',
            });
            const tRes = await this.httpText(`http://trackercdn.kugou.com/i/v2/?${tQs}`, {
              headers: this.kugouHeaders(),
              timeoutMs: 8_000,
            });
            if (tRes.status !== 200 || !tRes.text) continue;
            let t: any;
            try {
              t = JSON.parse(tRes.text);
            } catch {
              continue;
            }
            const candidates: string[] = Array.isArray(t?.url)
              ? t.url.filter((u: unknown): u is string => typeof u === 'string' && u.length > 0)
              : typeof t?.url === 'string' && t.url
                ? [t.url]
                : [];
            if (candidates.length === 0) continue;
            let selected = candidates.find(isPreferredKugouHost) ?? candidates[0];
            if (isPreferredKugouHost(selected)) selected = upgradeHttps(selected);
            maxBr = Math.round(Number(t.bitRate || bitrate * 1000) / 1000);
            best = { url: selected, size: Number(t.fileSize || 0), br: maxBr };
          }
        }
      } catch {
        // 回落到 playInfo 兜底
      }
    }
    if (best.url) return best;
    return this.urlKugouFallback(id);
  }

  private async urlKugouFallback(hash: string): Promise<SongUrlResult> {
    if (!hash.trim()) return { url: '', size: 0, br: -1 };
    const body = new URLSearchParams({ cmd: 'playInfo', hash: hash.trim(), from: 'mkugou' }).toString();
    const res = await this.httpText('http://m.kugou.com/app/i/getSongInfo.php', {
      method: 'POST',
      headers: { ...this.kugouHeaders(), 'Content-Type': 'application/x-www-form-urlencoded' },
      body,
      timeoutMs: 10_000,
    });
    if (res.status !== 200 || !res.text) return { url: '', size: 0, br: -1 };
    try {
      const j = JSON.parse(res.text);
      const candidates: string[] = [];
      if (typeof j.url === 'string' && j.url) candidates.push(j.url);
      if (Array.isArray(j.backup_url)) {
        for (const u of j.backup_url) {
          if (typeof u === 'string' && u) candidates.push(u);
        }
      }
      if (candidates.length === 0) return { url: '', size: 0, br: -1 };
      let selected = candidates.find(isPreferredKugouHost) ?? candidates[0];
      if (isPreferredKugouHost(selected)) selected = upgradeHttps(selected);
      return { url: selected, size: Number(j.fileSize || 0), br: 128 };
    } catch {
      return { url: '', size: 0, br: -1 };
    }
  }

  private async picKugou(hash: string): Promise<string> {
    const body = new URLSearchParams({ cmd: 'playInfo', hash, from: 'mkugou' }).toString();
    const res = await this.httpText('http://m.kugou.com/app/i/getSongInfo.php', {
      method: 'POST',
      headers: { ...this.kugouHeaders(), 'Content-Type': 'application/x-www-form-urlencoded' },
      body,
      timeoutMs: 10_000,
    });
    if (res.status !== 200 || !res.text) return '';
    try {
      const imgUrl = String(JSON.parse(res.text)?.imgUrl || '');
      return imgUrl ? imgUrl.replace('{size}', '400') : '';
    } catch {
      return '';
    }
  }

  private async lyricKugou(hash: string): Promise<SongLyricResult> {
    const sQs = new URLSearchParams({ keyword: ' - ', ver: '1', hash, client: 'mobi', man: 'yes' });
    const sRes = await this.httpText(`http://krcs.kugou.com/search?${sQs}`, {
      headers: this.kugouHeaders(),
      timeoutMs: 10_000,
    });
    if (sRes.status !== 200 || !sRes.text) return { lyric: '', tlyric: '' };
    let cand: any;
    try {
      cand = JSON.parse(sRes.text)?.candidates?.[0];
    } catch {
      return { lyric: '', tlyric: '' };
    }
    if (!cand?.accesskey || !cand?.id) return { lyric: '', tlyric: '' };
    const dQs = new URLSearchParams({
      charset: 'utf8',
      accesskey: String(cand.accesskey),
      id: String(cand.id),
      client: 'mobi',
      fmt: 'lrc',
      ver: '1',
    });
    const dRes = await this.httpText(`http://lyrics.kugou.com/download?${dQs}`, {
      headers: this.kugouHeaders(),
      timeoutMs: 10_000,
    });
    if (dRes.status !== 200 || !dRes.text) return { lyric: '', tlyric: '' };
    try {
      const content = String(JSON.parse(dRes.text)?.content || '');
      return { lyric: base64ToUtf8(content), tlyric: '' };
    } catch {
      return { lyric: '', tlyric: '' };
    }
  }

  private async commentsKugou(id: string, page: number, limit: number): Promise<CommentsResult> {
    const qs = new URLSearchParams({
      r: 'commentsv2/getCommentWithLike',
      code: 'fc4be23b4e972707f36b8a828a93ba8a',
      extdata: id,
      pagesize: String(limit),
      p: String(page),
    });
    const res = await this.httpText(`http://m.comment.service.kugou.com/index.php?${qs}`, {
      headers: this.kugouHeaders(),
      timeoutMs: 10_000,
    });
    if (res.status !== 200 || !res.text) return { hot_comment: [], comment: [] };
    try {
      const list = JSON.parse(res.text)?.list;
      if (!Array.isArray(list)) return { hot_comment: [], comment: [] };
      const mapped: CommentEntry[] = list.map((c: any) => ({
        id: c?.hash ?? '',
        user: {
          id: c?.user_id ?? null,
          name: String(c?.user_name || ''),
          avatar: upgradeHttps(String(c?.user_pic || '')),
        },
        time: String(c?.addtime || ''),
        content: String(c?.content || ''),
        source: 'kugou',
      }));
      return { hot_comment: [], comment: mapped };
    } catch {
      return { hot_comment: [], comment: [] };
    }
  }

  // ---------- 4. GD 音乐台 (joox / gd_netease) ----------

  private gdHeaders(): Record<string, string> {
    return {
      Referer: 'https://music.gdstudio.xyz/',
      Accept: 'application/json, text/plain, */*',
    };
  }

  private async searchGd(
    gdSource: string,
    outputSource: string,
    keyword: string,
    page: number,
    limit: number
  ): Promise<SongSearchItem[]> {
    const url = `${this.gdApiUrl}?types=search&source=${encodeURIComponent(gdSource)}&name=${encodeURIComponent(keyword)}&count=${limit}&pages=${page}`;
    const res = await this.httpText(url, { headers: this.gdHeaders(), timeoutMs: 12_000 });
    if (res.status !== 200 || !res.text) return [];
    let arr: any[];
    try {
      arr = JSON.parse(res.text);
    } catch {
      return [];
    }
    if (!Array.isArray(arr)) return [];
    const out: SongSearchItem[] = [];
    for (const item of arr) {
      if (!item || !item.id) continue;
      const id = String(item.id);
      const picId = String(item.pic_id || '');
      const urlId = String(item.url_id || id);
      const lyricId = String(item.lyric_id || id);
      const artists = Array.isArray(item.artist)
        ? item.artist.map((a: unknown) => String(a || '').trim()).filter(Boolean)
        : item.artist
          ? [String(item.artist).trim()]
          : [];
      let pic = '';
      if (gdSource === 'joox' && picId) {
        pic = /^https?:\/\//i.test(picId)
          ? upgradeHttps(picId)
          : `https://image.joox.com/JOOXcover/0/${encodeURIComponent(picId)}/300`;
      } else if (gdSource === 'netease' && DIGITS_REGEX.test(picId)) {
        pic = `https://p3.music.126.net/${neteaseEncryptId(picId)}/${picId}.jpg?param=300y300`;
      }
      out.push({
        id,
        name: String(item.name || ''),
        artist: artists,
        album: String(item.album || ''),
        pic_id: picId,
        url_id: urlId,
        lyric_id: lyricId,
        source: outputSource,
        pic,
      });
    }
    return out;
  }

  private async urlGd(gdSource: string, id: string, br: number): Promise<SongUrlResult> {
    const url = `${this.gdApiUrl}?types=url&source=${encodeURIComponent(gdSource)}&id=${encodeURIComponent(id)}&br=${br}`;
    const res = await this.httpText(url, { headers: this.gdHeaders(), timeoutMs: 12_000 });
    if (res.status !== 200 || !res.text) return { url: '', size: 0, br: -1 };
    try {
      const data = JSON.parse(res.text);
      if (!data?.url) return { url: '', size: 0, br: -1 };
      return {
        url: upgradeHttps(String(data.url)),
        size: Number(data.size || 0),
        br: Number(data.br || br),
      };
    } catch {
      return { url: '', size: 0, br: -1 };
    }
  }

  private async picGd(gdSource: string, picId: string): Promise<SongPicResult> {
    const url = `${this.gdApiUrl}?types=pic&source=${encodeURIComponent(gdSource)}&id=${encodeURIComponent(picId)}&size=300`;
    const res = await this.httpText(url, { headers: this.gdHeaders(), timeoutMs: 10_000 });
    if (res.status !== 200 || !res.text) return { url: '' };
    try {
      const data = JSON.parse(res.text);
      return { url: data?.url ? upgradeHttps(String(data.url)) : '' };
    } catch {
      return { url: '' };
    }
  }

  private async lyricGd(gdSource: string, id: string): Promise<SongLyricResult> {
    const url = `${this.gdApiUrl}?types=lyric&source=${encodeURIComponent(gdSource)}&id=${encodeURIComponent(id)}`;
    const res = await this.httpText(url, { headers: this.gdHeaders(), timeoutMs: 10_000 });
    if (res.status !== 200 || !res.text) return { lyric: '', tlyric: '' };
    try {
      const data = JSON.parse(res.text);
      return {
        lyric: String(data?.lyric || ''),
        tlyric: String(data?.tlyric || ''),
      };
    } catch {
      return { lyric: '', tlyric: '' };
    }
  }

  // ---------- 5. 酷我音乐 (kuwo) ----------

  private async searchKuwo(keyword: string, page: number, limit: number): Promise<SongSearchItem[]> {
    const pn = Math.max(0, page - 1);
    const url = `http://search.kuwo.cn/r.s?all=${encodeURIComponent(keyword)}&ft=music&itemset=web_2013&client=kt&pn=${pn}&rn=${limit}&rformat=json&encoding=utf8`;
    const res = await this.httpText(url, { headers: { Referer: 'http://www.kuwo.cn/' }, timeoutMs: 12_000 });
    if (res.status !== 200 || !res.text) return [];
    let list: any[];
    try {
      list = JSON.parse(kuwoSingleQuotedToJson(res.text))?.abslist ?? [];
    } catch {
      return [];
    }
    if (!Array.isArray(list)) return [];
    const out: SongSearchItem[] = [];
    for (const item of list) {
      if (!item || !item.MUSICRID) continue;
      const rid = String(item.MUSICRID).replace(/^MUSIC_/i, '');
      if (!rid) continue;
      const name = decodeHtmlEntities(String(item.SONGNAME || ''));
      const artistRaw = decodeHtmlEntities(String(item.ARTIST || ''));
      const artists = artistRaw
        .split('&')
        .map((x) => x.trim())
        .filter(Boolean);
      const album = decodeHtmlEntities(String(item.ALBUM || ''));
      const picShort = String(item.web_albumpic_short || '').trim();
      const pic = !picShort
        ? ''
        : /^https?:\/\//i.test(picShort)
          ? upgradeHttps(picShort)
          : `https://img1.kuwo.cn/star/albumcover/${picShort.replace(/^\/+/, '')}`;
      out.push({
        id: rid,
        name,
        artist: artists.length ? artists : artistRaw ? [artistRaw] : [],
        album,
        pic_id: rid,
        url_id: rid,
        lyric_id: rid,
        source: 'kuwo',
        pic,
      });
    }
    return out;
  }

  private async urlKuwo(id: string): Promise<SongUrlResult> {
    const rid = id.trim().replace(/^MUSIC_/i, '');
    if (!DIGITS_REGEX.test(rid)) return { url: '', size: 0, br: -1 };
    const url = `http://antiserver.kuwo.cn/anti.s?type=convert_url&rid=MUSIC_${rid}&format=mp3&response=url`;
    const res = await this.httpText(url, { headers: { Referer: 'http://www.kuwo.cn/' }, timeoutMs: 10_000 });
    const mp3 = res.text.trim();
    if (res.status === 200 && /^https?:\/\/\S+$/i.test(mp3)) {
      return { url: mp3, size: 0, br: 128 };
    }
    return { url: '', size: 0, br: -1 };
  }

  private async kuwoSongInfoAndLrc(id: string): Promise<any> {
    const rid = id.trim().replace(/^MUSIC_/i, '');
    if (!DIGITS_REGEX.test(rid)) return null;
    const res = await this.httpText(`http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=${rid}`, {
      headers: { Referer: 'http://m.kuwo.cn/' },
      timeoutMs: 10_000,
    });
    if (res.status !== 200 || !res.text) return null;
    try {
      return JSON.parse(res.text)?.data ?? null;
    } catch {
      return null;
    }
  }

  private async picKuwo(id: string): Promise<string> {
    const data = await this.kuwoSongInfoAndLrc(id);
    return data?.songinfo?.pic ? upgradeHttps(String(data.songinfo.pic)) : '';
  }

  private async lyricKuwo(id: string): Promise<SongLyricResult> {
    const data = await this.kuwoSongInfoAndLrc(id);
    const list = data?.lrclist;
    if (!Array.isArray(list)) return { lyric: '', tlyric: '' };
    const lines: string[] = [];
    let hasText = false;
    for (const row of list) {
      if (!row || row.time === undefined || row.time === null) continue;
      const rawTime = String(row.time).trim();
      if (!rawTime) continue;
      const sec = Number(rawTime);
      if (!Number.isFinite(sec) || sec < 0) continue;
      const totalCs = Math.round(sec * 100);
      const min = Math.floor(totalCs / 6000);
      const remCs = totalCs % 6000;
      const secInt = Math.floor(remCs / 100);
      const cs = remCs % 100;
      const text = decodeHtmlEntities(String(row.lineLyric || ''));
      if (text) hasText = true;
      lines.push(`[${String(min).padStart(2, '0')}:${String(secInt).padStart(2, '0')}.${String(cs).padStart(2, '0')}]${text}`);
    }
    if (!hasText) return { lyric: '', tlyric: '' };
    return { lyric: lines.join('\n'), tlyric: '' };
  }

  // ---------- 6. B 站音频 (bilibili) ----------

  private biliHeaders(): Record<string, string> {
    return {
      Referer: 'https://www.bilibili.com/',
      Origin: 'https://www.bilibili.com',
      Cookie: 'buvid3=infoc;',
    };
  }

  private async searchBilibili(keyword: string, page: number, limit: number): Promise<SongSearchItem[]> {
    const url = `https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=${encodeURIComponent(keyword)}&page=${page}&page_size=${limit}`;
    const res = await this.httpText(url, { headers: this.biliHeaders(), timeoutMs: 12_000 });
    if (res.status !== 200 || !res.text) return [];
    let results: any[] = [];
    try {
      results = JSON.parse(res.text)?.data?.result ?? [];
    } catch {
      return [];
    }
    if (!Array.isArray(results)) return [];
    const out: SongSearchItem[] = [];
    for (const item of results) {
      const bvid = String(item?.bvid || '').trim();
      if (!BVID_REGEX.test(bvid)) continue;
      const title = decodeHtmlEntities(String(item.title || ''));
      const author = decodeHtmlEntities(String(item.author || '')) || 'Bilibili';
      const duration = String(item.duration || '').trim();
      const pic = upgradeHttps(String(item.pic || ''));
      out.push({
        id: bvid,
        name: title,
        artist: [author],
        album: duration ? `B站 · ${duration}` : 'B站音频',
        pic_id: bvid,
        url_id: bvid,
        lyric_id: bvid,
        source: 'bilibili',
        pic,
      });
    }
    return out;
  }

  async resolveBilibiliAudioUrl(bvid: string, bypassCache = false): Promise<string> {
    const clean = (bvid || '').trim();
    if (!BVID_REGEX.test(clean)) return '';

    const now = Date.now();
    const cacheKey = `mkplayer:cache:bili_audio:${clean}`;
    if (bypassCache) {
      biliUrlMemoryCache.delete(clean);
      if (this.storage && this.cacheTtlSeconds > 0 && this.storage.deleteKey) {
        await this.storage.deleteKey(cacheKey).catch(() => {});
      }
    } else {
      const mem = biliUrlMemoryCache.get(clean);
      if (mem && mem.expiresAt > now && isAllowedBiliHost(mem.url)) {
        return mem.url;
      }
      if (this.storage && this.cacheTtlSeconds > 0) {
        const cached = await this.storage.getJson<{ url: string; expiresAt: number }>(cacheKey);
        if (cached && cached.expiresAt > now && isAllowedBiliHost(cached.url)) {
          biliUrlMemoryCache.set(clean, cached);
          return cached.url;
        }
      }
    }

    const hdr = this.biliHeaders();
    const plRes = await this.httpText(
      `https://api.bilibili.com/x/player/pagelist?bvid=${encodeURIComponent(clean)}`,
      { headers: hdr, timeoutMs: 10_000 }
    );
    if (plRes.status !== 200 || !plRes.text) return '';
    let cid = '';
    try {
      cid = String(JSON.parse(plRes.text)?.data?.[0]?.cid || '');
    } catch {
      return '';
    }
    if (!cid) return '';

    const puRes = await this.httpText(
      `https://api.bilibili.com/x/player/playurl?bvid=${encodeURIComponent(clean)}&cid=${encodeURIComponent(cid)}&fnval=16`,
      { headers: hdr, timeoutMs: 10_000 }
    );
    if (puRes.status !== 200 || !puRes.text) return '';
    let audioUrl = '';
    try {
      const data = JSON.parse(puRes.text)?.data;
      const audios = data?.dash?.audio;
      if (Array.isArray(audios) && audios.length > 0) {
        let bestAudio = audios[0];
        let bestBw = -1;
        for (const a of audios) {
          const bw = Number(a?.bandwidth || 0);
          if (bw > bestBw) {
            bestBw = bw;
            bestAudio = a;
          }
        }
        const candidates: string[] = [];
        const base = String(bestAudio?.baseUrl || bestAudio?.base_url || '');
        if (base) candidates.push(base);
        const backups = bestAudio?.backupUrl || bestAudio?.backup_url;
        if (Array.isArray(backups)) {
          for (const bu of backups) {
            if (typeof bu === 'string' && bu) candidates.push(bu);
          }
        }
        const valid = candidates.filter(isAllowedBiliHost);
        if (valid.length > 0) {
          audioUrl =
            valid.find((u) => {
              const h = new URL(u).hostname.toLowerCase();
              return h.startsWith('upos-') && !h.includes('mcdn');
            }) ??
            valid.find((u) => !new URL(u).hostname.toLowerCase().includes('mcdn')) ??
            valid[0];
        }
      } else if (data?.durl?.[0]?.url) {
        const durl = String(data.durl[0].url);
        if (isAllowedBiliHost(durl)) audioUrl = durl;
      }
    } catch {
      return '';
    }

    if (!audioUrl || !isAllowedBiliHost(audioUrl)) return '';
    const record = { url: audioUrl, expiresAt: now + 10 * 60 * 1000 };
    if (biliUrlMemoryCache.size >= 200) {
      for (const [k, v] of biliUrlMemoryCache) {
        if (v.expiresAt <= now) biliUrlMemoryCache.delete(k);
      }
      if (biliUrlMemoryCache.size >= 200) {
        const oldest = biliUrlMemoryCache.keys().next().value;
        if (oldest !== undefined) biliUrlMemoryCache.delete(oldest);
      }
    }
    biliUrlMemoryCache.set(clean, record);
    if (this.storage && this.cacheTtlSeconds > 0) {
      await this.storage.putJson(cacheKey, record, Math.min(600, this.cacheTtlSeconds)).catch(() => {});
    }
    return audioUrl;
  }

  private async urlBilibili(bvid: string): Promise<SongUrlResult> {
    const clean = (bvid || '').trim();
    if (!BVID_REGEX.test(clean)) return { url: '', size: 0, br: -1 };
    const real = await this.resolveBilibiliAudioUrl(clean);
    if (!real) return { url: '', size: 0, br: -1 };
    return {
      url: `api.php?types=bili_stream&id=${encodeURIComponent(clean)}`,
      size: 0,
      br: 192,
    };
  }

  private async picBilibili(bvid: string): Promise<string> {
    const clean = (bvid || '').trim();
    if (!BVID_REGEX.test(clean)) return '';
    const res = await this.httpText(
      `https://api.bilibili.com/x/web-interface/view?bvid=${encodeURIComponent(clean)}`,
      { headers: this.biliHeaders(), timeoutMs: 8_000 }
    );
    if (res.status !== 200 || !res.text) return '';
    try {
      return upgradeHttps(String(JSON.parse(res.text)?.data?.pic || ''));
    } catch {
      return '';
    }
  }

  /**
   * 边缘零拷贝流式代理 B 站音轨（支持 Range 拖拽、严格 BV 号校验与 3 跳重定向域名白名单防 SSRF）。
   */
  async streamBilibiliAudio(
    bvid: string,
    request: Request,
    downloadFilename?: string
  ): Promise<Response> {
    const clean = (bvid || '').trim();
    if (!BVID_REGEX.test(clean)) {
      return new Response('Invalid bvid', { status: 400, headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
    }

    const upstreamHeaders: Record<string, string> = {
      Referer: 'https://www.bilibili.com/',
      Origin: 'https://www.bilibili.com',
      'User-Agent': DESKTOP_UA,
    };
    const range = (request.headers.get('range') || '').trim();
    if (range && RANGE_REGEX.test(range)) {
      upstreamHeaders['Range'] = range;
    }

    let upstreamResp: Response | null = null;
    for (let attempt = 0; attempt < 2; attempt++) {
      const audioUrl = await this.resolveBilibiliAudioUrl(clean, attempt > 0);
      if (!audioUrl || !isAllowedBiliHost(audioUrl)) {
        return new Response('Audio stream unavailable', {
          status: 404,
          headers: { 'Content-Type': 'text/plain; charset=utf-8' },
        });
      }

      let currentUrl = audioUrl;
      let attemptResp: Response | null = null;
      let blocked = false;
      for (let hop = 0; hop <= 3; hop++) {
        if (!isAllowedBiliHost(currentUrl)) {
          blocked = true;
          break;
        }
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 15_000);
        let resp: Response;
        try {
          resp = await this.fetcher(currentUrl, {
            method: request.method === 'HEAD' ? 'HEAD' : 'GET',
            headers: upstreamHeaders,
            redirect: 'manual',
            signal: controller.signal,
          });
        } catch {
          clearTimeout(timer);
          attemptResp = null;
          break;
        }
        clearTimeout(timer);

        if ([301, 302, 303, 307, 308].includes(resp.status)) {
          const loc = resp.headers.get('location') || '';
          await resp.body?.cancel().catch(() => {});
          if (!loc) {
            attemptResp = null;
            break;
          }
          try {
            currentUrl = new URL(loc, currentUrl).toString();
          } catch {
            attemptResp = null;
            break;
          }
          continue;
        }
        attemptResp = resp;
        break;
      }

      if (blocked) {
        return new Response('Blocked redirect host', {
          status: 502,
          headers: { 'Content-Type': 'text/plain; charset=utf-8', 'X-Content-Type-Options': 'nosniff' },
        });
      }
      if (!attemptResp || attemptResp.status >= 400) {
        await attemptResp?.body?.cancel().catch(() => {});
        if (attempt === 0) {
          continue; // 缓存链接过期或节点不匹配，失效缓存后重新解析再试 1 次
        }
        return new Response(attemptResp ? 'Upstream audio error' : 'Upstream stream failed', {
          status: attemptResp ? attemptResp.status : 502,
          headers: { 'Content-Type': 'text/plain; charset=utf-8', 'X-Content-Type-Options': 'nosniff' },
        });
      }
      upstreamResp = attemptResp;
      break;
    }

    if (!upstreamResp || (upstreamResp.status >= 300 && upstreamResp.status < 400)) {
      return new Response('Upstream stream failed', {
        status: 502,
        headers: { 'Content-Type': 'text/plain; charset=utf-8', 'X-Content-Type-Options': 'nosniff' },
      });
    }

    const outHeaders = new Headers({ 'X-Content-Type-Options': 'nosniff' });
    const rawCt = (upstreamResp.headers.get('content-type') || '').toLowerCase();
    outHeaders.set(
      'Content-Type',
      !rawCt || rawCt.includes('octet-stream') || rawCt.startsWith('video/')
        ? 'audio/mp4'
        : upstreamResp.headers.get('content-type') || 'audio/mp4'
    );
    for (const h of ['content-length', 'content-range', 'accept-ranges', 'etag', 'last-modified']) {
      const val = upstreamResp.headers.get(h);
      if (val) outHeaders.set(h, val);
    }
    if (!outHeaders.has('accept-ranges')) {
      outHeaders.set('Accept-Ranges', 'bytes');
    }
    if (downloadFilename) {
      const safeName = downloadFilename.replace(/[\x00-\x1f\x7f\\/:*?"<>|]/g, '_').trim() || `${clean}.m4a`;
      outHeaders.set('Content-Disposition', `attachment; filename*=UTF-8''${encodeURIComponent(safeName)}`);
    }

    return new Response(upstreamResp.body, {
      status: upstreamResp.status,
      headers: outHeaders,
    });
  }

  // ---------- 7. Audius ----------

  private async searchAudius(keyword: string, page: number, limit: number): Promise<SongSearchItem[]> {
    if (page > 1) return [];
    const url = `https://discoveryprovider.audius.co/v1/tracks/search?query=${encodeURIComponent(keyword)}&limit=${limit}`;
    const res = await this.httpText(url, { headers: { Accept: 'application/json' }, timeoutMs: 12_000 });
    if (res.status !== 200 || !res.text) return [];
    let list: any[] = [];
    try {
      list = JSON.parse(res.text)?.data ?? [];
    } catch {
      return [];
    }
    if (!Array.isArray(list)) return [];
    const out: SongSearchItem[] = [];
    for (const item of list) {
      const id = String(item?.id || '').trim();
      if (!AUDIUS_ID_REGEX.test(id)) continue;
      const art = item.artwork || {};
      const pic = upgradeHttps(String(art['480x480'] || art['150x150'] || ''));
      out.push({
        id,
        name: String(item.title || ''),
        artist: [String(item.user?.name || 'Audius')],
        album: String(item.genre || 'Audius'),
        pic_id: id,
        url_id: id,
        lyric_id: id,
        source: 'audius',
        pic,
      });
    }
    return out;
  }

  private urlAudius(id: string): SongUrlResult {
    const clean = (id || '').trim();
    if (!AUDIUS_ID_REGEX.test(clean)) return { url: '', size: 0, br: -1 };
    return {
      url: `https://discoveryprovider.audius.co/v1/tracks/${encodeURIComponent(clean)}/stream`,
      size: 0,
      br: 320,
    };
  }

  private async picAudius(id: string): Promise<string> {
    const clean = (id || '').trim();
    if (!AUDIUS_ID_REGEX.test(clean)) return '';
    const res = await this.httpText(`https://discoveryprovider.audius.co/v1/tracks/${encodeURIComponent(clean)}`, {
      headers: { Accept: 'application/json' },
      timeoutMs: 8_000,
    });
    if (res.status !== 200 || !res.text) return '';
    try {
      const art = JSON.parse(res.text)?.data?.artwork || {};
      return upgradeHttps(String(art['480x480'] || art['150x150'] || ''));
    } catch {
      return '';
    }
  }

  // ---------- 8. 歌词兜底链路（网易云免费中文歌词 → LRCLIB） ----------

  async lyricFallbackChain(source: string, name: string, artist = ''): Promise<SongLyricResult> {
    const [cleanName, cleanArtist] = parseTitleAndArtistForLyric(source, name, artist);
    if (!cleanName) return { lyric: '', tlyric: '' };

    let plainBackup: SongLyricResult = { lyric: '', tlyric: '' };

    // Tier 1: 网易云免费歌词（含 VIP 曲目，中文歌词库最全）
    const ne = await this.lyricNeteaseFallback(cleanName, cleanArtist);
    if (hasLrcTimestamps(ne.lyric)) return ne;
    if (ne.lyric) plainBackup = ne;

    // Tier 2: LRCLIB 开源同步歌词（直接传入已清洗的歌名与歌手，避免二次解析破坏含连字符歌名）
    const lr = await this.lyricLrclibClean(cleanName, cleanArtist);
    if (hasLrcTimestamps(lr.lyric)) return lr;
    if (!plainBackup.lyric && lr.lyric) plainBackup = lr;

    return plainBackup;
  }

  private async lyricNeteaseFallback(cleanName: string, cleanArtist = ''): Promise<SongLyricResult> {
    const queries = [
      `${cleanName} ${cleanArtist}`.trim(),
      ...(cleanArtist ? [cleanName] : []),
    ];
    const normTarget = cleanName.toLowerCase().replace(/[\s\-_()（）【】[\]《》'",，.。!！?？·~～|｜/\\]+/g, '');
    const normArtist = cleanArtist.toLowerCase().replace(/[\s\-_()（）【】[\]《》'",，.。!！?？·~～|｜/\\]+/g, '');
    const neHeaders: Record<string, string> = {
      Referer: 'https://music.163.com/',
      Cookie: sanitizeHeaderValue(this.neteaseCookie) || DEFAULT_NETEASE_COOKIE,
      'X-Real-IP': randomChinaIp(),
    };
    let plainCandidate: SongLyricResult = { lyric: '', tlyric: '' };
    const triedIds = new Set<string>();

    for (const q of queries) {
      const searchUrl = `https://music.163.com/api/search/get/web?type=1&limit=6&offset=0&s=${encodeURIComponent(q)}`;
      const res = await this.httpText(searchUrl, {
        headers: neHeaders,
        timeoutMs: 8_000,
      });
      if (res.status !== 200 || !res.text) continue;
      let songs: any[] = [];
      try {
        songs = JSON.parse(res.text)?.result?.songs ?? [];
      } catch {
        continue;
      }
      if (!Array.isArray(songs) || songs.length === 0) continue;

      const ranked: Array<{ id: string; score: number }> = [];
      for (const s of songs) {
        if (!s?.id) continue;
        const sid = String(s.id);
        if (triedIds.has(sid)) continue;
        const sNorm = String(s.name || '')
          .toLowerCase()
          .replace(/[\s\-_()（）【】[\]《》'",，.。!！?？·~～|｜/\\]+/g, '');
        if (normTarget && (!sNorm || (!sNorm.includes(normTarget) && !normTarget.includes(sNorm)))) {
          continue;
        }
        const sArt = Array.isArray(s.artists)
          ? s.artists.map((a: any) => String(a?.name || '')).join('/')
          : '';
        const aNorm = sArt.toLowerCase().replace(/[\s\-_()（）【】[\]《》'",，.。!！?？·~～|｜/\\]+/g, '');
        let sc = sNorm === normTarget ? 50 : 25;
        if (normArtist && aNorm && (aNorm === normArtist || aNorm.includes(normArtist) || normArtist.includes(aNorm))) {
          sc += 30;
        }
        ranked.push({ id: sid, score: sc });
      }
      ranked.sort((a, b) => b.score - a.score);

      for (const cand of ranked.slice(0, 2)) {
        triedIds.add(cand.id);
        const lrcRes = await this.httpText(
          `https://music.163.com/api/song/lyric?id=${encodeURIComponent(cand.id)}&lv=1&tv=1`,
          { headers: neHeaders, timeoutMs: 8_000 }
        );
        if (lrcRes.status !== 200 || !lrcRes.text) continue;
        try {
          const lj = JSON.parse(lrcRes.text);
          const lrc = cleanLyricText(String(lj?.lrc?.lyric || ''));
          const tlrc = cleanLyricText(String(lj?.tlyric?.lyric || ''));
          if (hasLrcTimestamps(lrc) || hasLrcTimestamps(tlrc)) {
            return { lyric: lrc, tlyric: tlrc };
          }
          if (!plainCandidate.lyric && lrc) {
            plainCandidate = { lyric: lrc, tlyric: tlrc };
          }
        } catch {
          continue;
        }
      }
    }
    return plainCandidate;
  }

  async lyricLrclib(name: string, artist = ''): Promise<SongLyricResult> {
    const [cleanName, cleanArtist] = parseTitleAndArtistForLyric('', name, artist);
    return this.lyricLrclibClean(cleanName, cleanArtist);
  }

  private async lyricLrclibClean(cleanName: string, cleanArtist = ''): Promise<SongLyricResult> {
    if (!cleanName) return { lyric: '', tlyric: '' };
    const queries = [
      `${cleanName} ${cleanArtist.trim()}`.trim(),
      ...(cleanArtist.trim() ? [cleanName] : []),
    ];
    const normTarget = cleanName.toLowerCase().replace(/[\s\-_()（）【】[\]《》'",，.。!！?？·~～|｜/\\]+/g, '');
    let plainFallback = '';

    for (const q of queries) {
      const res = await this.httpText(`https://lrclib.net/api/search?q=${encodeURIComponent(q)}`, {
        headers: { Accept: 'application/json' },
        timeoutMs: 8_000,
      });
      if (res.status !== 200 || !res.text) continue;
      let arr: any[];
      try {
        arr = JSON.parse(res.text);
      } catch {
        continue;
      }
      if (!Array.isArray(arr) || arr.length === 0) continue;
      for (const item of arr) {
        if (!item) continue;
        const trackNorm = String(item.trackName || item.name || '')
          .toLowerCase()
          .replace(/[\s\-_()（）【】[\]《》'",，.。!！?？·~～|｜/\\]+/g, '');
        if (normTarget && (!trackNorm || (!trackNorm.includes(normTarget) && !normTarget.includes(trackNorm)))) {
          continue;
        }
        if (item.syncedLyrics) {
          return { lyric: cleanLyricText(String(item.syncedLyrics)), tlyric: '' };
        }
        if (!plainFallback && item.plainLyrics) {
          plainFallback = cleanLyricText(String(item.plainLyrics));
        }
      }
    }
    return { lyric: plainFallback, tlyric: '' };
  }
}

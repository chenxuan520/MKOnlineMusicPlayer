import type { SongSearchItem } from './types';

const HEAVY_GROUPS: string[][] = [
  ['dj', '慢摇', '串烧', '电音版', '蹦迪', 'remix', 'mashup', '土嗨', '广场舞', '舞曲'],
  ['live', '现场', '演唱会', '音乐节', '巡演', 'liveshow', '打歌'],
  [
    '变速', '加速', '降速', '减速', '升调', '降调',
    '0.8x', '0.85x', '0.9x', '1.1x', '1.2x', '1.25x', '1.5x',
    'speed up', 'sped up', 'slowed', 'nightcore',
  ],
  [
    '伴奏', 'ktv', '消音', '纯伴奏', 'instrumental',
    '3d环绕', '8d', '环绕版', '搞笑版', '鬼畜', '恶搞', '铃声', '片段', '试听版', '高潮版',
  ],
];

const MILD_KEYWORDS = ['翻唱', 'cover'];

function hasKeyword(text: string, kw: string): boolean {
  if (kw === 'dj' || kw === 'live' || kw === 'ktv' || kw === '8d') {
    const re = new RegExp(`(?<![a-z0-9])${kw}(?![a-z0-9])`, 'i');
    return re.test(text);
  }
  return text.includes(kw);
}

export function normalizeMatchText(text: string): string {
  return (text || '')
    .trim()
    .toLowerCase()
    .replace(/[\s\-_()（）【】[\]《》'",，.。!！?？·~～|｜/\\]+/g, '');
}

/**
 * 候选歌曲原版优先打分（与 PHP ExtraSources::scoreCandidate / Kotlin SongMatcher 完全同口径）：
 * - DJ / Live / 变速 / 伴奏 强扣分（-100），若搜索词命中同族词则豁免该族惩罚
 * - 翻唱 / cover 仅轻扣分（-10）
 */
export function scoreCandidate(
  song: Pick<SongSearchItem, 'name' | 'artist' | 'album'>,
  targetName: string,
  targetArtist = '',
  filterJunk = true
): number {
  const rawName = song.name || '';
  const rawAlbum = song.album || '';
  const rawArtist = Array.isArray(song.artist) ? song.artist.join('/') : String(song.artist || '');

  const haystack = `${rawName} ${rawAlbum} ${rawArtist}`.toLowerCase();
  const queryLower = `${targetName || ''} ${targetArtist || ''}`.toLowerCase();

  let score = 0;

  if (filterJunk) {
    for (const group of HEAVY_GROUPS) {
      if (group.some((kw) => hasKeyword(queryLower, kw))) {
        continue;
      }
      if (group.some((kw) => hasKeyword(haystack, kw))) {
        score -= 100;
        break;
      }
    }

    for (const kw of MILD_KEYWORDS) {
      if (queryLower.includes(kw)) continue;
      if (haystack.includes(kw)) {
        score -= 10;
        break;
      }
    }
  }

  const normTarget = normalizeMatchText(targetName);
  const normName = normalizeMatchText(rawName);
  if (normTarget && normName) {
    if (normName === normTarget) {
      score += 50;
    } else if (normName.includes(normTarget)) {
      score += 25;
    }
  }

  const normTargetArtist = normalizeMatchText(targetArtist);
  const normArtist = normalizeMatchText(rawArtist);
  if (normTargetArtist && normArtist) {
    if (
      normArtist === normTargetArtist ||
      normArtist.includes(normTargetArtist) ||
      normTargetArtist.includes(normArtist)
    ) {
      score += 30;
    }
  }

  if (rawAlbum.trim() !== '' && !rawAlbum.toLowerCase().includes('抖音')) {
    score += 10;
  }

  return score;
}

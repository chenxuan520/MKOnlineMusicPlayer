export interface SourceOption {
  id: string;
  name: string;
  enabled?: boolean;
}

export interface SongSearchItem {
  id: string;
  name: string;
  artist: string[];
  album: string;
  pic_id: string;
  url_id: string;
  lyric_id: string;
  source: string;
  pic: string;
  fee?: number;
  pay?: Record<string, unknown>;
  privilege?: number;
}

export interface SongUrlResult {
  url: string;
  size: number;
  br: number;
}

export interface SongPicResult {
  url: string;
}

export interface SongLyricResult {
  lyric: string;
  tlyric: string;
}

export interface CommentUser {
  id: string | number | null;
  name: string;
  avatar: string;
}

export interface CommentEntry {
  id: string | number;
  user: CommentUser;
  time: string;
  content: string;
  source: string;
}

export interface CommentsResult {
  hot_comment: CommentEntry[];
  comment: CommentEntry[];
}

export interface CollectionItem {
  id: string;
  name: string;
  artist: string;
  album: string;
  source: string;
  url_id: string;
  pic_id: string;
  lyric_id: string;
  pic: string;
}

export interface RemovedCollectionItem extends CollectionItem {
  removed_at: number;
}

export interface StorageAdapter {
  readonly backendName: string;
  getJson<T>(key: string): Promise<T | null>;
  putJson<T>(key: string, value: T, ttlSeconds?: number): Promise<void>;
  deleteKey?(key: string): Promise<void>;
}

export interface AppConfig {
  password: string;
  neteaseCookie: string;
  gdMusicApi: string;
  sourcesJson: string;
  forceHttps: boolean;
  enableJsonp: boolean;
  corsOrigin: string;
  cacheTtlSeconds: number;
}

export const DEFAULT_SOURCES: SourceOption[] = [
  { id: 'all', name: '聚合', enabled: true },
  { id: 'netease', name: '网易云', enabled: true },
  { id: 'tencent', name: 'QQ音乐', enabled: true },
  { id: 'joox', name: 'JOOX', enabled: true },
  { id: 'bilibili', name: 'B站', enabled: true },
  { id: 'kugou', name: '酷狗', enabled: true },
  { id: 'kuwo', name: '酷我', enabled: true },
  { id: 'audius', name: 'Audius', enabled: true },
  { id: 'gd_netease', name: '网易云·GD', enabled: false },
];

export const DEFAULT_GD_API = 'https://music-api.gdstudio.xyz/api.php';
export const DESKTOP_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36';

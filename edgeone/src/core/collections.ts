import type { CollectionItem, RemovedCollectionItem, StorageAdapter } from './types';

export const COLLECTIONS_KEY = 'mkplayer:collections';
export const REMOVED_KEY = 'mkplayer:removed';

export function sanitizeSource(source: string): string {
  const clean = (source || '').replace(/[^a-zA-Z0-9_-]/g, '');
  return clean || 'netease';
}

export async function handleCollectionsAction(
  params: Record<string, string>,
  storage: StorageAdapter
): Promise<Record<string, unknown>> {
  const action = params.action || '';
  const id = params.id || '';
  const rawSource = params.source || '';
  const source = rawSource ? sanitizeSource(rawSource) : '';
  const name = params.name || '';
  const artist = params.artist || '';
  const album = params.album || '';
  const pic = params.pic || '';
  const url_id = params.url_id || '';
  const pic_id = params.pic_id || '';
  const lyric_id = params.lyric_id || '';

  const collections: CollectionItem[] = (await storage.getJson<CollectionItem[]>(COLLECTIONS_KEY)) ?? [];

  const loadRemoved = async (): Promise<RemovedCollectionItem[]> => {
    return (await storage.getJson<RemovedCollectionItem[]>(REMOVED_KEY)) ?? [];
  };

  switch (action) {
    case 'add': {
      if (!id || !source) {
        return { success: false, message: '缺少歌曲 ID 或音源' };
      }
      const exists = collections.some((s) => String(s.id) === String(id) && String(s.source) === String(source));
      if (!exists) {
        collections.push({
          id,
          name,
          artist,
          album,
          source,
          url_id: url_id || id,
          pic_id,
          lyric_id: lyric_id || id,
          pic,
        });
        await storage.putJson(COLLECTIONS_KEY, collections);
        return { success: true, message: '歌曲已收藏' };
      }
      return { success: false, message: '歌曲已收藏' };
    }

    case 'remove': {
      const reason = params.reason || '';
      const idx = collections.findIndex((s) => String(s.id) === String(id) && String(s.source) === String(source));
      if (idx < 0) {
        return { success: false, message: '歌曲不在收藏列表中' };
      }
      const [removedSong] = collections.splice(idx, 1);
      await storage.putJson(COLLECTIONS_KEY, collections);

      if (reason === 'failed' && removedSong) {
        const removedList = await loadRemoved();
        const rIdx = removedList.findIndex((s) => String(s.id) === String(id) && String(s.source) === String(source));
        if (rIdx >= 0) removedList.splice(rIdx, 1);
        removedList.push({ ...removedSong, removed_at: Math.floor(Date.now() / 1000) });
        await storage.putJson(REMOVED_KEY, removedList);
      }
      return { success: true, message: '歌曲已取消收藏' };
    }

    case 'list': {
      return { success: true, collections: [...collections].reverse() };
    }

    case 'check': {
      const collected = collections.some((s) => String(s.id) === String(id) && String(s.source) === String(source));
      return { success: true, collected };
    }

    case 'reorder': {
      const raw = params.collections;
      if (!raw) {
        return { success: false, message: '缺少排序数据' };
      }
      let reordered: unknown;
      try {
        reordered = JSON.parse(raw);
      } catch {
        return { success: false, message: '排序数据格式错误' };
      }
      if (!Array.isArray(reordered)) {
        return { success: false, message: '排序数据格式错误' };
      }
      // 仅按客户端提供的 id+source 重排服务端存量记录，防止篡改字段
      const byKey = new Map<string, CollectionItem>();
      const existingKeys: string[] = [];
      for (const s of collections) {
        const k = `${String(s.id)}\0${String(s.source)}`;
        existingKeys.push(k);
        byKey.set(k, s);
      }
      const newKeys: string[] = [];
      const trustedOrdered: CollectionItem[] = [];
      for (const item of reordered) {
        if (!item || typeof item !== 'object') continue;
        const k = `${String((item as any).id ?? '')}\0${String((item as any).source ?? '')}`;
        newKeys.push(k);
        const found = byKey.get(k);
        if (found) trustedOrdered.push(found);
      }
      const sortedExisting = [...existingKeys].sort();
      const sortedNew = [...newKeys].sort();
      if (
        sortedExisting.length !== sortedNew.length ||
        trustedOrdered.length !== collections.length ||
        sortedExisting.some((k, i) => k !== sortedNew[i])
      ) {
        return { success: false, message: '排序数据不一致' };
      }
      // 客户端发来的是显示序（最新在前），落盘前反转回追加序（最早在前）
      await storage.putJson(COLLECTIONS_KEY, [...trustedOrdered].reverse());
      return { success: true, message: '收藏列表排序已保存' };
    }

    case 'removed_list': {
      const removedList = await loadRemoved();
      return { success: true, removed: [...removedList].reverse() };
    }

    case 'removed_add': {
      if (!id || !source) {
        return { success: false, message: '缺少歌曲 ID 或音源' };
      }
      const inCollection = collections.some((s) => String(s.id) === String(id) && String(s.source) === String(source));
      if (inCollection) {
        return { success: true, message: '歌曲仍在收藏中，跳过记录' };
      }
      const removedList = await loadRemoved();
      const rIdx = removedList.findIndex((s) => String(s.id) === String(id) && String(s.source) === String(source));
      if (rIdx >= 0) removedList.splice(rIdx, 1);
      removedList.push({
        id,
        name,
        artist,
        album,
        source,
        url_id: url_id || id,
        pic_id,
        lyric_id: lyric_id || id,
        pic,
        removed_at: Math.floor(Date.now() / 1000),
      });
      await storage.putJson(REMOVED_KEY, removedList);
      return { success: true, message: '已写入清除记录' };
    }

    case 'removed_clear': {
      await storage.putJson(REMOVED_KEY, []);
      return { success: true, message: '清除记录已清空' };
    }

    case 'removed_remove': {
      const removedList = await loadRemoved();
      const idx = removedList.findIndex((s) => String(s.id) === String(id) && String(s.source) === String(source));
      if (idx < 0) {
        return { success: false, message: '记录中不存在该歌曲' };
      }
      removedList.splice(idx, 1);
      await storage.putJson(REMOVED_KEY, removedList);
      return { success: true, message: '记录已删除' };
    }

    case 'removed_restore': {
      const removedList = await loadRemoved();
      const idx = removedList.findIndex((s) => String(s.id) === String(id) && String(s.source) === String(source));
      if (idx < 0) {
        return { success: false, message: '记录中不存在该歌曲' };
      }
      const [restoreRecord] = removedList.splice(idx, 1);
      const { removed_at: _unused, ...restoreSong } = restoreRecord;
      void _unused;

      const exists = collections.some((s) => String(s.id) === String(id) && String(s.source) === String(source));
      if (!exists) {
        collections.push(restoreSong);
        await storage.putJson(COLLECTIONS_KEY, collections);
      }
      await storage.putJson(REMOVED_KEY, removedList);
      return {
        success: true,
        message: exists ? '歌曲已在收藏中，已删除该记录' : '已恢复到收藏',
      };
    }

    case 'replace': {
      const old_id = params.old_id || '';
      const rawOldSource = params.old_source || '';
      const fromRemoved = params.from_removed === '1';

      if (!id || !rawSource || !old_id || !rawOldSource) {
        return { success: false, message: '替换参数不完整' };
      }
      const old_source = sanitizeSource(rawOldSource);

      const newSong: CollectionItem = {
        id,
        name,
        artist,
        album,
        source,
        url_id: url_id || id,
        pic_id,
        lyric_id: lyric_id || id,
        pic,
      };

      const removedList = await loadRemoved();
      const newExistsIdx = collections.findIndex(
        (s) => String(s.id) === String(id) && String(s.source) === String(source)
      );

      if (fromRemoved) {
        if (newExistsIdx < 0) {
          collections.push(newSong);
          await storage.putJson(COLLECTIONS_KEY, collections);
        }
        const rIdx = removedList.findIndex(
          (r) => String(r.id) === String(old_id) && String(r.source) === String(old_source)
        );
        if (rIdx >= 0) removedList.splice(rIdx, 1);
        await storage.putJson(REMOVED_KEY, removedList);
        return {
          success: true,
          message: newExistsIdx >= 0 ? '新音源已在收藏中，已清理原失效记录' : '已替换为新音源并加入收藏',
        };
      }

      const oldIdx = collections.findIndex(
        (s) => String(s.id) === String(old_id) && String(s.source) === String(old_source)
      );
      if (oldIdx < 0) {
        if (newExistsIdx < 0) {
          collections.push(newSong);
          await storage.putJson(COLLECTIONS_KEY, collections);
        }
        return { success: true, message: '已将新音源加入收藏' };
      }

      const oldSong = collections[oldIdx];
      if (newExistsIdx >= 0 && newExistsIdx !== oldIdx) {
        collections.splice(oldIdx, 1);
      } else {
        collections[oldIdx] = newSong;
      }
      await storage.putJson(COLLECTIONS_KEY, collections);

      if (oldSong && !(String(old_id) === String(id) && String(old_source) === String(source))) {
        const rIdx = removedList.findIndex(
          (r) => String(r.id) === String(old_id) && String(r.source) === String(old_source)
        );
        if (rIdx >= 0) removedList.splice(rIdx, 1);
        removedList.push({ ...oldSong, removed_at: Math.floor(Date.now() / 1000) });
        await storage.putJson(REMOVED_KEY, removedList);
      }
      return { success: true, message: '已原位替换为新音源' };
    }

    default:
      return { success: false, message: 'Invalid action' };
  }
}

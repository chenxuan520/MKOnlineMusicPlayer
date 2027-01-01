<?php
/**
 * 扩展音乐源适配器（PHP 7.4+ 兼容）
 *
 * 新增与修复音源：
 * - joox        : JOOX 音源（通过 GD 音乐台兼容 API，华语曲库全、320k MP3）
 * - gd_netease  : 网易云·GD 镜像（避免服务端直连网易云触发风控）
 * - kuwo        : 酷我音乐（免登录直连搜索 + antiserver 直链 + 歌词）
 * - bilibili    : B 站音频（免登录直连搜索 + pagelist/playurl DASH 音轨 + 服务端流代理）
 * - audius      : Audius 开放曲库（海外独立/电音全曲直放）
 * - tencent     : 修复旧 search_for_qq_cp 500 失效，改用 u.y.qq.com/cgi-bin/musicu.fcg
 * - kugou       : 补齐 m.kugou.com playInfo 播放链接兜底
 * - lrclib      : 开源同步歌词兜底（https://lrclib.net/api/search）
 */

namespace MkExtra;

class ExtraSources
{
    const DEFAULT_GD_API = 'https://music-api.gdstudio.xyz/api.php';
    const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36';

    private $gdApiUrl;
    private $cachePath;

    public function __construct($gdApiUrl = '', $cachePath = '')
    {
        $url = trim((string)$gdApiUrl);
        $this->gdApiUrl = $url !== '' ? $url : self::DEFAULT_GD_API;
        $this->cachePath = (string)$cachePath;
    }

    public static function isExtraSource($source)
    {
        return in_array($source, array('joox', 'gd_netease', 'kuwo', 'bilibili', 'audius'), true);
    }

    public static function sanitizeSource($source)
    {
        $clean = preg_replace('/[^a-zA-Z0-9_-]/', '', (string)$source);
        return $clean !== '' ? $clean : 'netease';
    }

    // ---------- 公共 HTTP 工具 ----------

    private function httpRequest($url, $headers = array(), $postBody = null, $timeout = 12)
    {
        $ch = curl_init();
        curl_setopt($ch, CURLOPT_URL, $url);
        curl_setopt($ch, CURLOPT_RETURNTRANSFER, true);
        curl_setopt($ch, CURLOPT_FOLLOWLOCATION, true);
        curl_setopt($ch, CURLOPT_CONNECTTIMEOUT, 8);
        curl_setopt($ch, CURLOPT_TIMEOUT, $timeout);
        curl_setopt($ch, CURLOPT_ENCODING, '');
        curl_setopt($ch, CURLOPT_SSL_VERIFYPEER, false);
        curl_setopt($ch, CURLOPT_SSL_VERIFYHOST, false);
        curl_setopt($ch, CURLOPT_USERAGENT, self::UA);

        $hdrList = array();
        foreach ($headers as $k => $v) {
            $hdrList[] = $k . ': ' . $v;
        }
        if (!empty($hdrList)) {
            curl_setopt($ch, CURLOPT_HTTPHEADER, $hdrList);
        }
        if ($postBody !== null) {
            curl_setopt($ch, CURLOPT_POST, true);
            curl_setopt($ch, CURLOPT_POSTFIELDS, $postBody);
        }

        $body = curl_exec($ch);
        $code = (int)curl_getinfo($ch, CURLINFO_HTTP_CODE);
        curl_close($ch);

        if ($body === false) {
            return array('code' => 0, 'body' => '');
        }
        return array('code' => $code, 'body' => $body);
    }

    private function decodeHtml($text)
    {
        $s = (string)$text;
        $s = str_replace(array('\\\\u0026', '\\u0026', '\\/'), array('&', '&', '/'), $s);
        $s = html_entity_decode($s, ENT_QUOTES | ENT_HTML5, 'UTF-8');
        $s = str_replace("\xC2\xA0", ' ', $s);
        return trim(preg_replace('/\s+/', ' ', $s));
    }

    /** 解码歌词 HTML 实体并剔除 UTF-8 BOM，同时保留换行结构。 */
    public static function cleanLyricText($text)
    {
        $s = (string)$text;
        if (substr($s, 0, 3) === "\xEF\xBB\xBF") {
            $s = substr($s, 3);
        }
        $s = html_entity_decode($s, ENT_QUOTES | ENT_HTML5, 'UTF-8');
        $s = str_replace("\xC2\xA0", ' ', $s);
        $s = str_replace(array("\r\n", "\r"), "\n", $s);
        return trim($s);
    }

    public static function hasLrcTimestamps($lrc)
    {
        return (bool)preg_match('/\[\d{1,3}:\d{1,2}(?:[.:]\d+)?\]/', (string)$lrc);
    }

    private function upgradeHttps($url)
    {
        $u = trim((string)$url);
        if (strpos($u, '//') === 0) {
            return 'https:' . $u;
        }
        if (stripos($u, 'http://') === 0) {
            return 'https://' . substr($u, 7);
        }
        return $u;
    }

    private function neteaseEncryptId($id)
    {
        $magic = '3go8&$8*3*3h0k(2)2';
        $idStr = (string)$id;
        $magicLen = strlen($magic);
        $idLen = strlen($idStr);
        $out = '';
        for ($i = 0; $i < $idLen; $i++) {
            $out .= chr(ord($idStr[$i]) ^ ord($magic[$i % $magicLen]));
        }
        $md5 = md5($out, true);
        return str_replace(array('/', '+'), array('_', '-'), base64_encode($md5));
    }

    // ---------- 统一分发 ----------

    public function search($source, $keyword, $page = 1, $limit = 20)
    {
        $page = max(1, (int)$page);
        $limit = max(1, min(50, (int)$limit));
        switch ($source) {
            case 'joox':
                return json_encode($this->searchGd('joox', 'joox', $keyword, $page, $limit));
            case 'gd_netease':
                return json_encode($this->searchGd('netease', 'gd_netease', $keyword, $page, $limit));
            case 'kuwo':
                return json_encode($this->searchKuwo($keyword, $page, $limit));
            case 'bilibili':
                return json_encode($this->searchBilibili($keyword, $page, $limit));
            case 'audius':
                return json_encode($this->searchAudius($keyword, $page, $limit));
            case 'tencent':
                return json_encode($this->searchTencent($keyword, $page, $limit));
            default:
                return '[]';
        }
    }

    public function url($source, $id, $br = 320, $selfApiBase = '')
    {
        switch ($source) {
            case 'joox':
                return json_encode($this->urlGd('joox', $id, $br));
            case 'gd_netease':
                return json_encode($this->urlGd('netease', $id, $br));
            case 'kuwo':
                return json_encode($this->urlKuwo($id));
            case 'bilibili':
                return json_encode($this->urlBilibili($id, $selfApiBase));
            case 'audius':
                return json_encode($this->urlAudius($id));
            default:
                return json_encode(array('url' => '', 'size' => 0, 'br' => -1));
        }
    }

    public function pic($source, $picId)
    {
        $picId = trim((string)$picId);
        if ($picId === '') {
            return json_encode(array('url' => ''));
        }
        switch ($source) {
            case 'joox':
                if (preg_match('/^https?:\/\//i', $picId)) {
                    return json_encode(array('url' => $this->upgradeHttps($picId)));
                }
                return json_encode(array('url' => 'https://image.joox.com/JOOXcover/0/' . rawurlencode($picId) . '/300'));
            case 'gd_netease':
                if (preg_match('/^\d+$/', $picId)) {
                    $enc = $this->neteaseEncryptId($picId);
                    return json_encode(array('url' => 'https://p3.music.126.net/' . $enc . '/' . $picId . '.jpg?param=300y300'));
                }
                return json_encode($this->picGd('netease', $picId));
            case 'kuwo':
                return json_encode(array('url' => $this->picKuwo($picId)));
            case 'bilibili':
                return json_encode(array('url' => $this->picBilibili($picId)));
            case 'audius':
                return json_encode(array('url' => $this->picAudius($picId)));
            default:
                return json_encode(array('url' => ''));
        }
    }

    public function lyric($source, $id, $name = '', $artist = '')
    {
        $res = array('lyric' => '', 'tlyric' => '');
        switch ($source) {
            case 'joox':
                $res = $this->lyricGd('joox', $id);
                break;
            case 'gd_netease':
                $res = $this->lyricGd('netease', $id);
                break;
            case 'kuwo':
                $res = $this->lyricKuwo($id);
                break;
            case 'bilibili':
            case 'audius':
                // 这些源本身无官方 LRC，走下方网易云 + LRCLIB 兜底
                break;
        }
        $res['lyric'] = self::cleanLyricText(isset($res['lyric']) ? $res['lyric'] : '');
        $res['tlyric'] = self::cleanLyricText(isset($res['tlyric']) ? $res['tlyric'] : '');
        if (!self::hasLrcTimestamps($res['lyric']) && trim((string)$name) !== '') {
            $fallback = $this->lyricFallbackChain($source, $name, $artist);
            if ($fallback['lyric'] !== '' && (self::hasLrcTimestamps($fallback['lyric']) || $res['lyric'] === '')) {
                $res = $fallback;
            }
        }
        return json_encode($res, JSON_UNESCAPED_UNICODE);
    }

    // ---------- 1. GD 音乐台（joox / gd_netease） ----------

    private function gdHeaders()
    {
        return array(
            'Referer' => 'https://music.gdstudio.xyz/',
            'Accept' => 'application/json, text/plain, */*',
        );
    }

    private function searchGd($gdSource, $outputSource, $keyword, $page, $limit)
    {
        $url = $this->gdApiUrl . '?types=search'
            . '&source=' . rawurlencode($gdSource)
            . '&name=' . rawurlencode($keyword)
            . '&count=' . $limit
            . '&pages=' . $page;
        $resp = $this->httpRequest($url, $this->gdHeaders(), null, 12);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array();
        }
        $arr = json_decode($resp['body'], true);
        if (!is_array($arr)) {
            return array();
        }
        $out = array();
        foreach ($arr as $item) {
            if (!is_array($item) || empty($item['id'])) {
                continue;
            }
            $id = (string)$item['id'];
            $picId = isset($item['pic_id']) ? (string)$item['pic_id'] : '';
            $urlId = !empty($item['url_id']) ? (string)$item['url_id'] : $id;
            $lyricId = !empty($item['lyric_id']) ? (string)$item['lyric_id'] : $id;
            $artists = array();
            if (isset($item['artist']) && is_array($item['artist'])) {
                foreach ($item['artist'] as $a) {
                    if (is_string($a) && trim($a) !== '') {
                        $artists[] = trim($a);
                    }
                }
            } elseif (isset($item['artist']) && is_string($item['artist'])) {
                $artists[] = trim($item['artist']);
            }
            $pic = '';
            if ($gdSource === 'joox' && $picId !== '') {
                $pic = preg_match('/^https?:\/\//i', $picId)
                    ? $this->upgradeHttps($picId)
                    : ('https://image.joox.com/JOOXcover/0/' . rawurlencode($picId) . '/300');
            } elseif ($gdSource === 'netease' && preg_match('/^\d+$/', $picId)) {
                $pic = 'https://p3.music.126.net/' . $this->neteaseEncryptId($picId) . '/' . $picId . '.jpg?param=300y300';
            }
            $out[] = array(
                'id' => $id,
                'name' => isset($item['name']) ? (string)$item['name'] : '',
                'artist' => $artists,
                'album' => isset($item['album']) ? (string)$item['album'] : '',
                'pic_id' => $picId,
                'url_id' => $urlId,
                'lyric_id' => $lyricId,
                'source' => $outputSource,
                'pic' => $pic,
            );
        }
        return $out;
    }

    private function urlGd($gdSource, $id, $br = 320)
    {
        $url = $this->gdApiUrl . '?types=url'
            . '&source=' . rawurlencode($gdSource)
            . '&id=' . rawurlencode($id)
            . '&br=' . (int)$br;
        $resp = $this->httpRequest($url, $this->gdHeaders(), null, 12);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        $data = json_decode($resp['body'], true);
        if (!is_array($data) || empty($data['url'])) {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        return array(
            'url' => $this->upgradeHttps($data['url']),
            'size' => isset($data['size']) ? (int)$data['size'] : 0,
            'br' => isset($data['br']) ? (int)$data['br'] : (int)$br,
        );
    }

    private function picGd($gdSource, $picId)
    {
        $url = $this->gdApiUrl . '?types=pic'
            . '&source=' . rawurlencode($gdSource)
            . '&id=' . rawurlencode($picId)
            . '&size=300';
        $resp = $this->httpRequest($url, $this->gdHeaders(), null, 10);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array('url' => '');
        }
        $data = json_decode($resp['body'], true);
        return array('url' => (is_array($data) && !empty($data['url'])) ? $this->upgradeHttps($data['url']) : '');
    }

    private function lyricGd($gdSource, $id)
    {
        $url = $this->gdApiUrl . '?types=lyric'
            . '&source=' . rawurlencode($gdSource)
            . '&id=' . rawurlencode($id);
        $resp = $this->httpRequest($url, $this->gdHeaders(), null, 10);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array('lyric' => '', 'tlyric' => '');
        }
        $data = json_decode($resp['body'], true);
        if (!is_array($data)) {
            return array('lyric' => '', 'tlyric' => '');
        }
        return array(
            'lyric' => isset($data['lyric']) ? (string)$data['lyric'] : '',
            'tlyric' => isset($data['tlyric']) ? (string)$data['tlyric'] : '',
        );
    }

    // ---------- 2. 酷我音乐 (kuwo) ----------

    /**
     * 安全地把酷我单引号伪 JSON 转换为标准双引号 JSON，
     * 避免英文歌名中的撇号（Don't）或双引号导致 json_decode 失败。
     */
    private function kuwoSingleQuotedToJson($raw)
    {
        $len = strlen($raw);
        $out = '';
        $inStr = false;
        for ($i = 0; $i < $len; $i++) {
            $ch = $raw[$i];
            if ($inStr) {
                if ($ch === '\\' && $i + 1 < $len) {
                    $next = $raw[$i + 1];
                    if ($next === "'") {
                        $out .= "'";
                    } elseif (
                        $next === '"' || $next === '\\' || $next === '/' ||
                        $next === 'b' || $next === 'f' || $next === 'n' || $next === 'r' || $next === 't' ||
                        ($next === 'u' && $i + 5 < $len && preg_match('/^[0-9a-fA-F]{4}$/', substr($raw, $i + 2, 4)))
                    ) {
                        $out .= '\\' . $next;
                    } else {
                        $out .= '\\\\' . (ord($next) < 0x20 ? ' ' : $next);
                    }
                    $i++;
                    continue;
                }
                if ($ch === "'") {
                    // 仅当后续非空白字符为 JSON 分隔符时才闭合字符串，兼容歌名内的单引号
                    $j = $i + 1;
                    while ($j < $len && ($raw[$j] === ' ' || $raw[$j] === "\t" || $raw[$j] === "\r" || $raw[$j] === "\n")) {
                        $j++;
                    }
                    $nextChar = $j < $len ? $raw[$j] : '';
                    if ($nextChar === '' || $nextChar === ',' || $nextChar === ':' || $nextChar === '}' || $nextChar === ']') {
                        $inStr = false;
                        $out .= '"';
                    } else {
                        $out .= "'";
                    }
                } elseif ($ch === '"') {
                    $out .= '\\"';
                } elseif (ord($ch) < 0x20) {
                    $out .= ' ';
                } else {
                    $out .= $ch;
                }
            } else {
                if ($ch === "'") {
                    $inStr = true;
                    $out .= '"';
                } else {
                    $out .= $ch;
                }
            }
        }
        return $out;
    }

    private function searchKuwo($keyword, $page, $limit)
    {
        $pn = max(0, $page - 1);
        $url = 'http://search.kuwo.cn/r.s?all=' . rawurlencode($keyword)
            . '&ft=music&itemset=web_2013&client=kt&pn=' . $pn
            . '&rn=' . $limit . '&rformat=json&encoding=utf8';
        $resp = $this->httpRequest($url, array('Referer' => 'http://www.kuwo.cn/'), null, 12);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array();
        }
        $json = $this->kuwoSingleQuotedToJson($resp['body']);
        $data = json_decode($json, true);
        if (!is_array($data) || empty($data['abslist']) || !is_array($data['abslist'])) {
            return array();
        }
        $out = array();
        foreach ($data['abslist'] as $item) {
            if (!is_array($item) || empty($item['MUSICRID'])) {
                continue;
            }
            $rid = preg_replace('/^MUSIC_/i', '', (string)$item['MUSICRID']);
            if ($rid === '') {
                continue;
            }
            $name = $this->decodeHtml(isset($item['SONGNAME']) ? $item['SONGNAME'] : '');
            $artistRaw = $this->decodeHtml(isset($item['ARTIST']) ? $item['ARTIST'] : '');
            $artists = array_values(array_filter(array_map('trim', explode('&', $artistRaw))));
            if (empty($artists) && $artistRaw !== '') {
                $artists = array($artistRaw);
            }
            $album = $this->decodeHtml(isset($item['ALBUM']) ? $item['ALBUM'] : '');
            $picShort = isset($item['web_albumpic_short']) ? trim((string)$item['web_albumpic_short']) : '';
            $pic = '';
            if ($picShort !== '') {
                $pic = strpos($picShort, 'http') === 0
                    ? $this->upgradeHttps($picShort)
                    : 'https://img1.kuwo.cn/star/albumcover/' . ltrim($picShort, '/');
            }
            $out[] = array(
                'id' => $rid,
                'name' => $name,
                'artist' => $artists,
                'album' => $album,
                'pic_id' => $rid,
                'url_id' => $rid,
                'lyric_id' => $rid,
                'source' => 'kuwo',
                'pic' => $pic,
            );
        }
        return $out;
    }

    private function urlKuwo($id)
    {
        $rid = preg_replace('/^MUSIC_/i', '', trim((string)$id));
        if (!preg_match('/^[0-9]+$/', $rid)) {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        $url = 'http://antiserver.kuwo.cn/anti.s?type=convert_url&rid=MUSIC_' . $rid . '&format=mp3&response=url';
        $resp = $this->httpRequest($url, array('Referer' => 'http://www.kuwo.cn/'), null, 10);
        $mp3 = trim((string)$resp['body']);
        if ($resp['code'] === 200 && preg_match('/^https?:\/\/\S+$/i', $mp3)) {
            return array('url' => $mp3, 'size' => 0, 'br' => 128);
        }
        return array('url' => '', 'size' => 0, 'br' => -1);
    }

    private function kuwoSongInfoAndLrc($id)
    {
        $rid = preg_replace('/^MUSIC_/i', '', trim((string)$id));
        if (!preg_match('/^[0-9]+$/', $rid)) {
            return null;
        }
        $url = 'http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=' . $rid;
        $resp = $this->httpRequest($url, array('Referer' => 'http://m.kuwo.cn/'), null, 10);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return null;
        }
        $j = json_decode($resp['body'], true);
        return (is_array($j) && isset($j['data']) && is_array($j['data'])) ? $j['data'] : null;
    }

    private function picKuwo($id)
    {
        $data = $this->kuwoSongInfoAndLrc($id);
        if (!$data || empty($data['songinfo']['pic'])) {
            return '';
        }
        return $this->upgradeHttps($data['songinfo']['pic']);
    }

    private function lyricKuwo($id)
    {
        $data = $this->kuwoSongInfoAndLrc($id);
        if (!$data || empty($data['lrclist']) || !is_array($data['lrclist'])) {
            return array('lyric' => '', 'tlyric' => '');
        }
        $lines = array();
        $hasText = false;
        foreach ($data['lrclist'] as $row) {
            if (!is_array($row) || !isset($row['time']) || !isset($row['lineLyric'])) {
                continue;
            }
            $timeRaw = trim((string)$row['time']);
            if ($timeRaw === '' || !is_numeric($timeRaw)) {
                continue;
            }
            $sec = (float)$timeRaw;
            if ($sec < 0) {
                continue;
            }
            $totalCs = (int)round($sec * 100);
            $min = (int)floor($totalCs / 6000);
            $remCs = $totalCs % 6000;
            $secInt = (int)floor($remCs / 100);
            $cs = $remCs % 100;
            $lineText = $this->decodeHtml((string)$row['lineLyric']);
            if ($lineText !== '') {
                $hasText = true;
            }
            $lines[] = sprintf('[%02d:%02d.%02d]%s', $min, $secInt, $cs, $lineText);
        }
        if (!$hasText) {
            return array('lyric' => '', 'tlyric' => '');
        }
        return array('lyric' => implode("\n", $lines), 'tlyric' => '');
    }

    // ---------- 3. B 站音频 (bilibili) ----------

    private function biliHeaders()
    {
        return array(
            'Referer' => 'https://www.bilibili.com/',
            'Origin' => 'https://www.bilibili.com',
            'Cookie' => 'buvid3=infoc;',
        );
    }

    private function searchBilibili($keyword, $page, $limit)
    {
        $url = 'https://api.bilibili.com/x/web-interface/search/type?search_type=video'
            . '&keyword=' . rawurlencode($keyword)
            . '&page=' . $page
            . '&page_size=' . $limit;
        $resp = $this->httpRequest($url, $this->biliHeaders(), null, 12);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array();
        }
        $j = json_decode($resp['body'], true);
        $results = isset($j['data']['result']) && is_array($j['data']['result']) ? $j['data']['result'] : array();
        $out = array();
        foreach ($results as $item) {
            if (!is_array($item) || empty($item['bvid'])) {
                continue;
            }
            $bvid = trim((string)$item['bvid']);
            if (!preg_match('/^BV[0-9A-Za-z]{10}$/', $bvid)) {
                continue;
            }
            $title = $this->decodeHtml(strip_tags(isset($item['title']) ? (string)$item['title'] : ''));
            $author = $this->decodeHtml(isset($item['author']) ? (string)$item['author'] : 'Bilibili');
            $duration = isset($item['duration']) ? trim((string)$item['duration']) : '';
            $pic = isset($item['pic']) ? $this->upgradeHttps($item['pic']) : '';
            $out[] = array(
                'id' => $bvid,
                'name' => $title,
                'artist' => array($author),
                'album' => $duration !== '' ? ('B站 · ' . $duration) : 'B站音频',
                'pic_id' => $bvid,
                'url_id' => $bvid,
                'lyric_id' => $bvid,
                'source' => 'bilibili',
                'pic' => $pic,
            );
        }
        return $out;
    }

    public function resolveBilibiliAudioUrl($bvid, $bypassCache = false)
    {
        $bvid = trim((string)$bvid);
        if (!preg_match('/^BV[0-9A-Za-z]{10}$/', $bvid)) {
            return '';
        }

        // 复用短时缓存（10 分钟），避免浏览器 Range 拖拽播放时反复打 B 站 API
        $cacheFile = '';
        if ($this->cachePath !== '' && is_dir($this->cachePath)) {
            $cacheFile = rtrim($this->cachePath, '/') . '/bili_audio_' . $bvid . '.json';
            if ($bypassCache) {
                if (file_exists($cacheFile)) {
                    @unlink($cacheFile);
                }
            } elseif (file_exists($cacheFile) && (time() - filemtime($cacheFile)) < 600) {
                $cached = json_decode((string)file_get_contents($cacheFile), true);
                if (is_array($cached) && !empty($cached['url']) && $this->isAllowedBiliHost((string)$cached['url'])) {
                    return (string)$cached['url'];
                }
            }
        }

        $hdr = $this->biliHeaders();
        $plResp = $this->httpRequest('https://api.bilibili.com/x/player/pagelist?bvid=' . rawurlencode($bvid), $hdr, null, 10);
        if ($plResp['code'] !== 200 || $plResp['body'] === '') {
            return '';
        }
        $plJson = json_decode($plResp['body'], true);
        $cid = isset($plJson['data'][0]['cid']) ? (string)$plJson['data'][0]['cid'] : '';
        if ($cid === '') {
            return '';
        }

        $puUrl = 'https://api.bilibili.com/x/player/playurl?bvid=' . rawurlencode($bvid)
            . '&cid=' . rawurlencode($cid) . '&fnval=16';
        $puResp = $this->httpRequest($puUrl, $hdr, null, 10);
        if ($puResp['code'] !== 200 || $puResp['body'] === '') {
            return '';
        }
        $puJson = json_decode($puResp['body'], true);
        $audioUrl = '';
        $audios = isset($puJson['data']['dash']['audio']) && is_array($puJson['data']['dash']['audio'])
            ? $puJson['data']['dash']['audio'] : array();
        if (!empty($audios)) {
            $bestAudio = null;
            $bestBw = -1;
            foreach ($audios as $a) {
                if (!is_array($a)) {
                    continue;
                }
                $bw = isset($a['bandwidth']) ? (int)$a['bandwidth'] : 0;
                if ($bw > $bestBw) {
                    $bestBw = $bw;
                    $bestAudio = $a;
                }
            }
            if (is_array($bestAudio)) {
                $candidates = array();
                $base = !empty($bestAudio['baseUrl']) ? (string)$bestAudio['baseUrl']
                    : (isset($bestAudio['base_url']) ? (string)$bestAudio['base_url'] : '');
                if ($base !== '') {
                    $candidates[] = $base;
                }
                $backups = !empty($bestAudio['backupUrl']) && is_array($bestAudio['backupUrl'])
                    ? $bestAudio['backupUrl']
                    : (!empty($bestAudio['backup_url']) && is_array($bestAudio['backup_url']) ? $bestAudio['backup_url'] : array());
                foreach ($backups as $bu) {
                    if (is_string($bu) && $bu !== '') {
                        $candidates[] = $bu;
                    }
                }
                $valid = array();
                foreach ($candidates as $u) {
                    if ($this->isAllowedBiliHost($u)) {
                        $valid[] = $u;
                    }
                }
                if (!empty($valid)) {
                    // 优先选择官方 upos 镜像节点，避开跨网易超时的地域 PCDN/mcdn 节点
                    $picked = '';
                    foreach ($valid as $u) {
                        $h = strtolower((string)parse_url($u, PHP_URL_HOST));
                        if (strpos($h, 'upos-') === 0 && strpos($h, 'mcdn') === false) {
                            $picked = $u;
                            break;
                        }
                    }
                    if ($picked === '') {
                        foreach ($valid as $u) {
                            $h = strtolower((string)parse_url($u, PHP_URL_HOST));
                            if (strpos($h, 'mcdn') === false) {
                                $picked = $u;
                                break;
                            }
                        }
                    }
                    $audioUrl = $picked !== '' ? $picked : $valid[0];
                }
            }
        } elseif (!empty($puJson['data']['durl'][0]['url'])) {
            $audioUrl = (string)$puJson['data']['durl'][0]['url'];
        }

        if ($audioUrl !== '' && !$this->isAllowedBiliHost($audioUrl)) {
            return '';
        }
        if ($audioUrl !== '' && $cacheFile !== '') {
            @file_put_contents($cacheFile, json_encode(array('url' => $audioUrl, 'ts' => time())));
        }
        return $audioUrl;
    }

    private function isAllowedBiliHost($url)
    {
        $parts = parse_url($url);
        if (!is_array($parts) || empty($parts['scheme']) || empty($parts['host'])) {
            return false;
        }
        $scheme = strtolower($parts['scheme']);
        if ($scheme !== 'http' && $scheme !== 'https') {
            return false;
        }
        $host = strtolower($parts['host']);
        $allowedSuffixes = array('.bilivideo.com', '.bilivideo.cn', '.bilivideo.net', '.hdslb.com');
        foreach ($allowedSuffixes as $suffix) {
            if (substr($host, -strlen($suffix)) === $suffix) {
                return true;
            }
        }
        return false;
    }

    private function urlBilibili($bvid, $selfApiBase = '')
    {
        $bvid = trim((string)$bvid);
        if (!preg_match('/^BV[0-9A-Za-z]{10}$/', $bvid)) {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        $real = $this->resolveBilibiliAudioUrl($bvid);
        if ($real === '') {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        // 统一返回相对路径，避免反向代理未透传端口（如 :5206）或 X-Forwarded-Proto 导致协议/端口错配；
        // Web 端浏览器与 Android 端 Api.resolveRelativeServerUrl() 均会自动按当前入口地址补全。
        $streamUrl = 'api.php?types=bili_stream&id=' . rawurlencode($bvid);
        return array('url' => $streamUrl, 'size' => 0, 'br' => 192);
    }

    private function picBilibili($bvid)
    {
        $bvid = trim((string)$bvid);
        if (!preg_match('/^BV[0-9A-Za-z]{10}$/', $bvid)) {
            return '';
        }
        $resp = $this->httpRequest('https://api.bilibili.com/x/web-interface/view?bvid=' . rawurlencode($bvid), $this->biliHeaders(), null, 8);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return '';
        }
        $j = json_decode($resp['body'], true);
        return !empty($j['data']['pic']) ? $this->upgradeHttps($j['data']['pic']) : '';
    }

    /**
     * 为浏览器 <audio> 和服务端模式代理 B 站音频流（附带 Referer 与 Range 透传）。
     * 仅接受严格校验过的 BV 号，并验证目标域名为 B 站 CDN，杜绝 SSRF。
     */
    public function streamBilibiliAudio($bvid, $downloadFilename = '')
    {
        $bvid = trim((string)$bvid);
        if (!preg_match('/^BV[0-9A-Za-z]{10}$/', $bvid)) {
            http_response_code(400);
            header('Content-Type: text/plain; charset=utf-8');
            echo 'Invalid bvid';
            exit;
        }

        if (function_exists('set_time_limit')) {
            @set_time_limit(0);
        }
        while (ob_get_level() > 0) {
            @ob_end_clean();
        }

        $reqHeaders = array(
            'Referer: https://www.bilibili.com/',
            'Origin: https://www.bilibili.com',
        );
        if (!empty($_SERVER['HTTP_RANGE']) && preg_match('/^bytes=(\d+-\d*|-\d+)$/', trim($_SERVER['HTTP_RANGE']))) {
            $reqHeaders[] = 'Range: ' . trim($_SERVER['HTTP_RANGE']);
        }

        $safeDownloadName = '';
        if (trim((string)$downloadFilename) !== '') {
            $safeDownloadName = trim(preg_replace('/[\x00-\x1f\x7f\\\\\/:*?"<>|]/', '_', (string)$downloadFilename));
            if ($safeDownloadName === '' || $safeDownloadName === '.' || $safeDownloadName === '..') {
                $safeDownloadName = $bvid . '.m4a';
            }
        }

        for ($attempt = 0; $attempt < 2; $attempt++) {
            $audioUrl = $this->resolveBilibiliAudioUrl($bvid, $attempt > 0);
            if ($audioUrl === '' || !$this->isAllowedBiliHost($audioUrl)) {
                http_response_code(404);
                header('Content-Type: text/plain; charset=utf-8');
                echo 'Audio stream unavailable';
                exit;
            }

            // 手动跟随最多 3 次重定向并逐跳校验域名，避免 302 头部污染下游且杜绝开放重定向 SSRF
            $finalUrl = $audioUrl;
            $probeStatus = 200;
            for ($hop = 0; $hop < 3; $hop++) {
                $probe = curl_init();
                curl_setopt($probe, CURLOPT_URL, $finalUrl);
                curl_setopt($probe, CURLOPT_NOBODY, true);
                curl_setopt($probe, CURLOPT_RETURNTRANSFER, true);
                curl_setopt($probe, CURLOPT_FOLLOWLOCATION, false);
                curl_setopt($probe, CURLOPT_PROTOCOLS, CURLPROTO_HTTP | CURLPROTO_HTTPS);
                curl_setopt($probe, CURLOPT_HTTPHEADER, array('Referer: https://www.bilibili.com/', 'Origin: https://www.bilibili.com'));
                curl_setopt($probe, CURLOPT_USERAGENT, self::UA);
                curl_setopt($probe, CURLOPT_SSL_VERIFYPEER, false);
                curl_setopt($probe, CURLOPT_SSL_VERIFYHOST, false);
                curl_setopt($probe, CURLOPT_CONNECTTIMEOUT, 8);
                curl_setopt($probe, CURLOPT_TIMEOUT, 10);
                $loc = '';
                curl_setopt($probe, CURLOPT_HEADERFUNCTION, function ($ch, $line) use (&$loc) {
                    if (stripos($line, 'Location:') === 0) {
                        $loc = trim(substr($line, 9));
                    }
                    return strlen($line);
                });
                curl_exec($probe);
                $st = (int)curl_getinfo($probe, CURLINFO_HTTP_CODE);
                curl_close($probe);
                $probeStatus = $st;
                if (in_array($st, array(301, 302, 303, 307, 308), true) && $loc !== '') {
                    if (strpos($loc, '//') === 0) {
                        $loc = 'https:' . $loc;
                    } elseif (strpos($loc, '/') === 0) {
                        $parts = parse_url($finalUrl);
                        if (is_array($parts) && !empty($parts['scheme']) && !empty($parts['host'])) {
                            $port = !empty($parts['port']) ? ':' . $parts['port'] : '';
                            $loc = $parts['scheme'] . '://' . $parts['host'] . $port . $loc;
                        }
                    }
                    if (!$this->isAllowedBiliHost($loc)) {
                        http_response_code(502);
                        header('Content-Type: text/plain; charset=utf-8');
                        echo 'Blocked redirect host';
                        exit;
                    }
                    $finalUrl = $loc;
                    continue;
                }
                break;
            }

            // 若缓存链接已过期/失效(0 / 4xx / 5xx)或重定向超限，清缓存重试一次
            if ($attempt === 0 && ($probeStatus === 0 || $probeStatus >= 300)) {
                continue;
            }
            if ($probeStatus === 0 || $probeStatus >= 300) {
                http_response_code($probeStatus >= 400 ? $probeStatus : 502);
                header('Content-Type: text/plain; charset=utf-8');
                echo 'Audio stream unavailable';
                exit;
            }

            $bytesSent = 0;
            $ch = curl_init();
            curl_setopt($ch, CURLOPT_URL, $finalUrl);
            curl_setopt($ch, CURLOPT_HTTPHEADER, $reqHeaders);
            curl_setopt($ch, CURLOPT_USERAGENT, self::UA);
            curl_setopt($ch, CURLOPT_FOLLOWLOCATION, false);
            curl_setopt($ch, CURLOPT_PROTOCOLS, CURLPROTO_HTTP | CURLPROTO_HTTPS);
            curl_setopt($ch, CURLOPT_SSL_VERIFYPEER, false);
            curl_setopt($ch, CURLOPT_SSL_VERIFYHOST, false);
            curl_setopt($ch, CURLOPT_CONNECTTIMEOUT, 10);
            curl_setopt($ch, CURLOPT_TIMEOUT, 0);
            $headerMap = array(
                'content-type' => 'Content-Type',
                'content-length' => 'Content-Length',
                'content-range' => 'Content-Range',
                'accept-ranges' => 'Accept-Ranges',
                'etag' => 'ETag',
                'last-modified' => 'Last-Modified',
            );
            $sentDisposition = false;
            $upstreamStatus = 200;
            curl_setopt($ch, CURLOPT_HEADERFUNCTION, function ($ch, $headerLine) use ($headerMap, $safeDownloadName, &$sentDisposition, &$upstreamStatus) {
                $len = strlen($headerLine);
                $trimmed = trim($headerLine);
                if (preg_match('/^HTTP\/\S+\s+(\d{3})/i', $trimmed, $m)) {
                    $upstreamStatus = (int)$m[1];
                    http_response_code($upstreamStatus);
                    header('X-Content-Type-Options: nosniff', true);
                    if ($upstreamStatus >= 200 && $upstreamStatus < 300 && $safeDownloadName !== '' && !$sentDisposition) {
                        header("Content-Disposition: attachment; filename*=UTF-8''" . rawurlencode($safeDownloadName), true);
                        $sentDisposition = true;
                    }
                    return $len;
                }
                $colon = strpos($trimmed, ':');
                if ($colon !== false) {
                    $name = strtolower(trim(substr($trimmed, 0, $colon)));
                    $value = trim(substr($trimmed, $colon + 1));
                    if (isset($headerMap[$name])) {
                        if ($name === 'content-type') {
                            if ($upstreamStatus >= 400) {
                                $value = 'text/plain; charset=utf-8';
                            } elseif (stripos($value, 'octet-stream') !== false || stripos($value, 'video/') === 0 || $value === '') {
                                $value = 'audio/mp4';
                            }
                        }
                        header($headerMap[$name] . ': ' . $value, true);
                    }
                }
                return $len;
            });
            curl_setopt($ch, CURLOPT_WRITEFUNCTION, function ($ch, $chunk) use (&$bytesSent) {
                $n = strlen($chunk);
                $bytesSent += $n;
                echo $chunk;
                if (function_exists('flush')) {
                    @flush();
                }
                return $n;
            });
            $ok = curl_exec($ch);
            curl_close($ch);
            if (!$ok && $bytesSent === 0 && !headers_sent()) {
                if ($attempt === 0) {
                    continue;
                }
                http_response_code(502);
                header('Content-Type: text/plain; charset=utf-8');
                echo 'Upstream stream failed';
            }
            exit;
        }
        exit;
    }

    // ---------- 4. Audius 开放曲库 (audius) ----------

    private function searchAudius($keyword, $page, $limit)
    {
        if ($page > 1) {
            return array();
        }
        $url = 'https://discoveryprovider.audius.co/v1/tracks/search?query='
            . rawurlencode($keyword) . '&limit=' . $limit;
        $resp = $this->httpRequest($url, array('Accept' => 'application/json'), null, 12);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array();
        }
        $j = json_decode($resp['body'], true);
        $list = isset($j['data']) && is_array($j['data']) ? $j['data'] : array();
        $out = array();
        foreach ($list as $item) {
            if (!is_array($item) || empty($item['id'])) {
                continue;
            }
            $id = (string)$item['id'];
            $title = isset($item['title']) ? (string)$item['title'] : '';
            $artist = isset($item['user']['name']) ? (string)$item['user']['name'] : 'Audius';
            $genre = isset($item['genre']) ? (string)$item['genre'] : 'Audius';
            $art = isset($item['artwork']) && is_array($item['artwork']) ? $item['artwork'] : array();
            $pic = '';
            if (!empty($art['480x480'])) {
                $pic = $this->upgradeHttps($art['480x480']);
            } elseif (!empty($art['150x150'])) {
                $pic = $this->upgradeHttps($art['150x150']);
            }
            $out[] = array(
                'id' => $id,
                'name' => $title,
                'artist' => array($artist),
                'album' => $genre !== '' ? $genre : 'Audius',
                'pic_id' => $id,
                'url_id' => $id,
                'lyric_id' => $id,
                'source' => 'audius',
                'pic' => $pic,
            );
        }
        return $out;
    }

    private function urlAudius($id)
    {
        $id = trim((string)$id);
        if (!preg_match('/^[0-9A-Za-z_-]+$/', $id)) {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        return array(
            'url' => 'https://discoveryprovider.audius.co/v1/tracks/' . rawurlencode($id) . '/stream',
            'size' => 0,
            'br' => 320,
        );
    }

    private function picAudius($id)
    {
        $id = trim((string)$id);
        if (!preg_match('/^[0-9A-Za-z_-]+$/', $id)) {
            return '';
        }
        $resp = $this->httpRequest('https://discoveryprovider.audius.co/v1/tracks/' . rawurlencode($id), array('Accept' => 'application/json'), null, 8);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return '';
        }
        $j = json_decode($resp['body'], true);
        $art = isset($j['data']['artwork']) && is_array($j['data']['artwork']) ? $j['data']['artwork'] : array();
        if (!empty($art['480x480'])) {
            return $this->upgradeHttps($art['480x480']);
        }
        return !empty($art['150x150']) ? $this->upgradeHttps($art['150x150']) : '';
    }

    // ---------- 5. 修复 QQ 音乐搜索 (musicu.fcg) ----------

    public function searchTencent($keyword, $page = 1, $limit = 20)
    {
        $payload = json_encode(array(
            'req_1' => array(
                'method' => 'DoSearchForQQMusicDesktop',
                'module' => 'music.search.SearchCgiService',
                'param' => array(
                    'num_per_page' => (int)$limit,
                    'page_num' => (int)$page,
                    'query' => (string)$keyword,
                    'search_type' => 0,
                ),
            ),
        ));
        $resp = $this->httpRequest(
            'https://u.y.qq.com/cgi-bin/musicu.fcg',
            array(
                'Referer' => 'https://y.qq.com/',
                'Content-Type' => 'application/json',
            ),
            $payload,
            12
        );
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return $this->searchTencentVkeysFallback($keyword, $page, $limit);
        }
        $j = json_decode($resp['body'], true);
        $list = isset($j['req_1']['data']['body']['song']['list']) && is_array($j['req_1']['data']['body']['song']['list'])
            ? $j['req_1']['data']['body']['song']['list'] : array();
        if (empty($list)) {
            return $this->searchTencentVkeysFallback($keyword, $page, $limit);
        }
        $out = array();
        foreach ($list as $item) {
            if (!is_array($item)) {
                continue;
            }
            $mid = !empty($item['mid']) ? (string)$item['mid'] : (isset($item['songmid']) ? (string)$item['songmid'] : '');
            if ($mid === '') {
                continue;
            }
            $artists = array();
            if (!empty($item['singer']) && is_array($item['singer'])) {
                foreach ($item['singer'] as $s) {
                    if (!empty($s['name'])) {
                        $artists[] = (string)$s['name'];
                    }
                }
            }
            $albumName = !empty($item['album']['name']) ? (string)$item['album']['name']
                : (!empty($item['album']['title']) ? (string)$item['album']['title']
                    : (isset($item['albumname']) ? (string)$item['albumname'] : ''));
            $albumMid = !empty($item['album']['mid']) ? (string)$item['album']['mid']
                : (isset($item['albummid']) ? (string)$item['albummid'] : '');
            $pic = $albumMid !== ''
                ? 'https://y.gtimg.cn/music/photo_new/T002R300x300M000' . $albumMid . '.jpg?max_age=2592000'
                : '';
            $out[] = array(
                'id' => $mid,
                'name' => !empty($item['name']) ? (string)$item['name'] : (isset($item['songname']) ? (string)$item['songname'] : ''),
                'artist' => $artists,
                'album' => $albumName,
                'pic_id' => $albumMid,
                'url_id' => $mid,
                'lyric_id' => $mid,
                'source' => 'tencent',
                'pic' => $pic,
                'pay' => isset($item['pay']) && is_array($item['pay']) ? $item['pay'] : array(),
            );
        }
        return $out;
    }

    private function searchTencentVkeysFallback($keyword, $page = 1, $limit = 20)
    {
        $url = 'https://api.vkeys.cn/v2/music/tencent?word=' . rawurlencode($keyword)
            . '&num=' . (int)$limit . '&page=' . (int)$page;
        $resp = $this->httpRequest($url, array('Accept' => 'application/json'), null, 10);
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array();
        }
        $j = json_decode($resp['body'], true);
        $list = isset($j['data']) && is_array($j['data']) ? $j['data'] : array();
        $out = array();
        foreach ($list as $item) {
            if (!is_array($item) || empty($item['mid'])) {
                continue;
            }
            $mid = (string)$item['mid'];
            $isPaid = (isset($item['pay']) && $item['pay'] === '付费') ? 1 : 0;
            $coverUrl = isset($item['cover']) ? $this->upgradeHttps($item['cover']) : '';
            $albumMid = '';
            if ($coverUrl !== '' && preg_match('/T002R\d+x\d+M000([0-9A-Za-z]+)/', $coverUrl, $cm)) {
                $albumMid = $cm[1];
            }
            $out[] = array(
                'id' => $mid,
                'name' => isset($item['song']) ? (string)$item['song'] : '',
                'artist' => array(isset($item['singer']) ? (string)$item['singer'] : ''),
                'album' => isset($item['album']) ? (string)$item['album'] : '',
                'pic_id' => $albumMid,
                'url_id' => $mid,
                'lyric_id' => $mid,
                'source' => 'tencent',
                'pic' => $coverUrl,
                'pay' => array('pay_play' => $isPaid),
            );
        }
        return $out;
    }

    // ---------- 6. 酷狗 playInfo 播放地址兜底 ----------

    public function urlKugouFallback($hash)
    {
        $hash = trim((string)$hash);
        if ($hash === '') {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        $resp = $this->httpRequest(
            'http://m.kugou.com/app/i/getSongInfo.php',
            array('Content-Type' => 'application/x-www-form-urlencoded'),
            http_build_query(array('cmd' => 'playInfo', 'hash' => $hash, 'from' => 'mkugou')),
            10
        );
        if ($resp['code'] !== 200 || $resp['body'] === '') {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        $j = json_decode($resp['body'], true);
        if (!is_array($j)) {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        $candidates = array();
        if (!empty($j['url']) && is_string($j['url'])) {
            $candidates[] = $j['url'];
        }
        if (!empty($j['backup_url']) && is_array($j['backup_url'])) {
            foreach ($j['backup_url'] as $u) {
                if (is_string($u) && $u !== '') {
                    $candidates[] = $u;
                }
            }
        }
        if (empty($candidates)) {
            return array('url' => '', 'size' => 0, 'br' => -1);
        }
        $selected = $candidates[0];
        foreach ($candidates as $u) {
            if ($this->isPreferredKugouHost($u)) {
                $selected = $this->upgradeHttps($u);
                break;
            }
        }
        return array(
            'url' => $selected,
            'size' => isset($j['fileSize']) ? (int)$j['fileSize'] : 0,
            'br' => 128,
        );
    }

    private function isPreferredKugouHost($url)
    {
        $host = strtolower((string)parse_url($url, PHP_URL_HOST));
        if ($host === '') {
            return false;
        }
        return substr($host, -10) === '.kugou.com' && substr($host, -13) !== '.tx.kugou.com';
    }

    // ---------- 7. 歌词三级兜底（网易云免费歌词 → LRCLIB） ----------

    /**
     * 清洗歌名与歌手，特别处理 B 站标题噪音（UP主昵称、Hi-Res/MV/4K/无损/副标题等）。
     * @return array array($cleanName, $cleanArtist)
     */
    public function parseTitleAndArtistForLyric($source, $name, $artist = '')
    {
        $rawName = trim((string)$name);
        $rawArtist = trim((string)$artist);
        // B 站的 artist 通常是 UP 主昵称而非原唱歌手，先忽略，尝试从标题拆分真实歌手
        $effectiveArtist = ($source === 'bilibili') ? '' : $rawArtist;

        $cleanName = $rawName;
        // 1. 优先提取书名号内的歌名，并尝试从书名号前后提取歌手
        if (preg_match('/《([^》]+)》/u', $rawName, $m)) {
            $cleanName = trim($m[1]);
            if ($effectiveArtist === '') {
                $outside = trim(str_replace($m[0], ' ', $rawName));
                $outside = preg_replace('/【[^】]*】|\[[^\]]*\]|\([^)]*\)|（[^）]*）/u', ' ', $outside);
                $outside = preg_replace('/[｜|\/\-—–]+/u', ' ', $outside);
                $outside = preg_replace('/(?<![a-z0-9])(hi-?res|flac|mv|4k|8k|hq|sq|official|video|audio|lyrics?|hd|hdr|1080p|60fps)(?![a-z0-9])/i', ' ', $outside);
                $outside = preg_replace('/(无损音质|无损|纯享版?|完整版|歌词版?|循环歌曲|单曲循环|高清修复|修复版|动态歌词|官方)/u', ' ', $outside);
                $outside = trim(preg_replace('/\s+/', ' ', $outside));
                $outsideLen = function_exists('mb_strlen') ? mb_strlen($outside, 'UTF-8') : strlen($outside);
                if ($outside !== '' && $outsideLen <= 16) {
                    $effectiveArtist = $outside;
                }
            }
            return array($cleanName, $effectiveArtist);
        }

        // 2. 去掉常见括号与视频修饰噪声；若去完为空则回退到括号内文字（如【晴天】）
        $stripped = preg_replace('/【[^】]*】|\[[^\]]*\]|\([^)]*\)|（[^）]*）/u', ' ', $rawName);
        $stripped = preg_replace('/[｜|].*$/u', ' ', $stripped);
        $stripped = preg_replace('/(?<![a-z0-9])(hi-?res|flac|mv|4k|8k|hq|sq|official|video|audio|lyrics?|hd|hdr|1080p|60fps)(?![a-z0-9])/i', ' ', $stripped);
        $stripped = preg_replace('/(无损音质|无损|纯享版?|完整版|歌词版?|循环歌曲|单曲循环|高清修复|修复版|动态歌词|官方)/u', ' ', $stripped);
        $stripped = trim(preg_replace('/\s+/', ' ', $stripped));
        if ($stripped === '') {
            if (preg_match('/[【\[（(]([^】\]）)]+)[】\]）)]/u', $rawName, $bm)) {
                $stripped = trim($bm[1]);
            }
        }
        if ($stripped !== '') {
            $cleanName = $stripped;
        }

        // 3. 若形如 "歌手 - 歌名" 且缺少歌手，拆分两段（要求 ASCII '-' 两侧有空白，避免误拆 Anti-Hero）
        if ($effectiveArtist === '' && preg_match('/^(.{1,24}?)(?:\s+-\s+|\s*[—–]\s*)(.{1,48})$/u', $cleanName, $sm)) {
            $effectiveArtist = trim($sm[1]);
            $cleanName = trim($sm[2]);
        }

        return array(trim($cleanName), trim($effectiveArtist));
    }

    /** 统一歌词兜底：先查网易云免费中文歌词（不限 VIP），未命中再查 LRCLIB。 */
    public function lyricFallbackChain($source, $name, $artist = '')
    {
        list($cleanName, $cleanArtist) = $this->parseTitleAndArtistForLyric($source, $name, $artist);
        if ($cleanName === '') {
            return array('lyric' => '', 'tlyric' => '');
        }

        $plainBackup = array('lyric' => '', 'tlyric' => '');

        // Tier 1: 网易云免费歌词（含 VIP 曲目，中文覆盖率最高）
        $ne = $this->lyricNeteaseFallback($cleanName, $cleanArtist);
        if (self::hasLrcTimestamps($ne['lyric'])) {
            return $ne;
        }
        if ($ne['lyric'] !== '') {
            $plainBackup = $ne;
        }

        // Tier 2: LRCLIB 开源同步歌词（直接传入已清洗结果，避免二次解析破坏含连字符歌名）
        $lr = $this->lyricLrclibClean($cleanName, $cleanArtist);
        if (self::hasLrcTimestamps($lr['lyric'])) {
            return $lr;
        }
        if ($plainBackup['lyric'] === '' && $lr['lyric'] !== '') {
            $plainBackup = $lr;
        }
        return $plainBackup;
    }

    /** 通过网易云搜索 + 免费歌词接口获取中文同步歌词（即使歌曲是 VIP，歌词依然完全免费）。 */
    public function lyricNeteaseFallback($cleanName, $cleanArtist = '')
    {
        $cleanName = trim((string)$cleanName);
        if ($cleanName === '') {
            return array('lyric' => '', 'tlyric' => '');
        }
        $queries = array();
        $withArt = trim($cleanName . ' ' . trim((string)$cleanArtist));
        if ($withArt !== '') $queries[] = $withArt;
        if (trim((string)$cleanArtist) !== '' && $cleanName !== $withArt) $queries[] = $cleanName;

        $normTarget = self::normalizeMatchText($cleanName);
        $normArtist = self::normalizeMatchText($cleanArtist);
        $plainCandidate = array('lyric' => '', 'tlyric' => '');
        $triedIds = array();

        foreach ($queries as $q) {
            $searchUrl = 'https://music.163.com/api/search/get/web?type=1&limit=6&offset=0&s=' . rawurlencode($q);
            $resp = $this->httpRequest($searchUrl, array('Referer' => 'https://music.163.com/'), null, 8);
            if ($resp['code'] !== 200 || $resp['body'] === '') {
                continue;
            }
            $j = json_decode($resp['body'], true);
            $songs = isset($j['result']['songs']) && is_array($j['result']['songs']) ? $j['result']['songs'] : array();
            if (empty($songs)) {
                continue;
            }
            $ranked = array();
            foreach ($songs as $s) {
                if (empty($s['id'])) continue;
                $sid = (string)$s['id'];
                if (isset($triedIds[$sid])) continue;
                $sName = isset($s['name']) ? (string)$s['name'] : '';
                $sNorm = self::normalizeMatchText($sName);
                if ($normTarget !== '' && ($sNorm === '' || (!self::strContains($sNorm, $normTarget) && !self::strContains($normTarget, $sNorm)))) {
                    continue;
                }
                $sArt = '';
                if (!empty($s['artists']) && is_array($s['artists'])) {
                    $parts = array();
                    foreach ($s['artists'] as $ar) {
                        if (!empty($ar['name'])) $parts[] = (string)$ar['name'];
                    }
                    $sArt = implode('/', $parts);
                }
                $sc = ($sNorm === $normTarget ? 50 : 25);
                if ($normArtist !== '' && $sArt !== '') {
                    $aNorm = self::normalizeMatchText($sArt);
                    if ($aNorm === $normArtist || self::strContains($aNorm, $normArtist) || self::strContains($normArtist, $aNorm)) {
                        $sc += 30;
                    }
                }
                $ranked[] = array('id' => $sid, 'score' => $sc);
            }
            usort($ranked, function ($a, $b) {
                return $b['score'] - $a['score'];
            });

            foreach (array_slice($ranked, 0, 2) as $cand) {
                $triedIds[$cand['id']] = true;
                $lrcResp = $this->httpRequest(
                    'https://music.163.com/api/song/lyric?id=' . rawurlencode($cand['id']) . '&lv=1&tv=1',
                    array('Referer' => 'https://music.163.com/'),
                    null,
                    8
                );
                if ($lrcResp['code'] !== 200 || $lrcResp['body'] === '') continue;
                $lj = json_decode($lrcResp['body'], true);
                $lrc = self::cleanLyricText(isset($lj['lrc']['lyric']) ? $lj['lrc']['lyric'] : '');
                $tlrc = self::cleanLyricText(isset($lj['tlyric']['lyric']) ? $lj['tlyric']['lyric'] : '');
                if (self::hasLrcTimestamps($lrc) || self::hasLrcTimestamps($tlrc)) {
                    return array('lyric' => $lrc, 'tlyric' => $tlrc);
                }
                if ($plainCandidate['lyric'] === '' && $lrc !== '') {
                    $plainCandidate = array('lyric' => $lrc, 'tlyric' => $tlrc);
                }
            }
        }
        return $plainCandidate;
    }

    public function lyricLrclib($name, $artist = '')
    {
        list($cleanName, $cleanArtist) = $this->parseTitleAndArtistForLyric('', $name, $artist);
        return $this->lyricLrclibClean($cleanName, $cleanArtist);
    }

    private function lyricLrclibClean($cleanName, $cleanArtist = '')
    {
        if ($cleanName === '') {
            return array('lyric' => '', 'tlyric' => '');
        }
        $queries = array();
        $q = trim($cleanName . ' ' . trim((string)$cleanArtist));
        if ($q !== '') $queries[] = $q;
        if (trim((string)$cleanArtist) !== '' && $cleanName !== $q) $queries[] = $cleanName;

        $normTarget = self::normalizeMatchText($cleanName);
        $plainFallback = '';

        foreach ($queries as $query) {
            $url = 'https://lrclib.net/api/search?q=' . rawurlencode($query);
            $resp = $this->httpRequest($url, array('Accept' => 'application/json'), null, 8);
            if ($resp['code'] !== 200 || $resp['body'] === '') {
                continue;
            }
            $arr = json_decode($resp['body'], true);
            if (!is_array($arr) || empty($arr)) {
                continue;
            }
            foreach ($arr as $item) {
                if (!is_array($item)) continue;
                $trackNorm = self::normalizeMatchText(isset($item['trackName']) ? $item['trackName'] : (isset($item['name']) ? $item['name'] : ''));
                if ($normTarget !== '' && ($trackNorm === '' || (!self::strContains($trackNorm, $normTarget) && !self::strContains($normTarget, $trackNorm)))) {
                    continue;
                }
                if (!empty($item['syncedLyrics'])) {
                    return array('lyric' => self::cleanLyricText($item['syncedLyrics']), 'tlyric' => '');
                }
                if ($plainFallback === '' && !empty($item['plainLyrics'])) {
                    $plainFallback = self::cleanLyricText($item['plainLyrics']);
                }
            }
        }
        return array('lyric' => $plainFallback, 'tlyric' => '');
    }

    // ---------- 8. 候选歌曲打分（强过滤 DJ / Live / 变速 / 伴奏；翻唱仅轻扣） & 聚合搜索 ----------

    private static function toLowerUtf8($text)
    {
        $s = (string)$text;
        return function_exists('mb_strtolower') ? mb_strtolower($s, 'UTF-8') : strtolower($s);
    }

    private static function strContains($haystack, $needle)
    {
        if ($needle === '') return false;
        return function_exists('mb_strpos')
            ? (mb_strpos($haystack, $needle, 0, 'UTF-8') !== false)
            : (strpos($haystack, $needle) !== false);
    }

    private static function normalizeMatchText($text)
    {
        $s = self::toLowerUtf8(trim((string)$text));
        $s = preg_replace('/[\s\-_()（）【】\[\]《》\'",，.。!！?？·~～|｜\/\\\\]+/u', '', $s);
        return $s;
    }

    /**
     * 对候选歌曲做原版优先打分：
     * - DJ / Remix / Live / 现场 / 变速 / 伴奏 / 3D环绕 等强扣分（-100），除非搜索词本身带该词
     * - 翻唱 / cover 仅轻扣（-10），有原版优先原版，无原版时可正常采用
     */
    public static function scoreCandidate($song, $targetName, $targetArtist = '', $filterJunk = true)
    {
        $rawName = isset($song['name']) ? (string)$song['name'] : '';
        $rawAlbum = isset($song['album']) ? (string)$song['album'] : '';
        $rawArtist = '';
        if (isset($song['artist'])) {
            $rawArtist = is_array($song['artist']) ? implode('/', $song['artist']) : (string)$song['artist'];
        }

        $haystack = self::toLowerUtf8($rawName . ' ' . $rawAlbum . ' ' . $rawArtist);
        $queryLower = self::toLowerUtf8((string)$targetName . ' ' . (string)$targetArtist);

        $score = 0;

        if ($filterJunk) {
            // 强惩罚词分组：搜索词命中某组（如主动搜 DJ）时，不惩罚该组内同族词
            $heavyGroups = array(
                array('dj', '慢摇', '串烧', '电音版', '蹦迪', 'remix', 'mashup', '土嗨', '广场舞', '舞曲'),
                array('live', '现场', '演唱会', '音乐节', '巡演', 'liveshow', '打歌'),
                array('变速', '加速', '降速', '减速', '升调', '降调', '0.8x', '0.85x', '0.9x', '1.1x', '1.2x', '1.25x', '1.5x', 'speed up', 'sped up', 'slowed', 'nightcore'),
                array('伴奏', 'ktv', '消音', '纯伴奏', 'instrumental', '3d环绕', '8d', '环绕版', '搞笑版', '鬼畜', '恶搞', '铃声', '片段', '试听版', '高潮版'),
            );
            $hasKw = function ($text, $kw) {
                if ($kw === 'dj' || $kw === 'live' || $kw === 'ktv' || $kw === '8d') {
                    return (bool)preg_match('/(?<![a-z0-9])' . preg_quote($kw, '/') . '(?![a-z0-9])/i', $text);
                }
                return ExtraSources::strContains($text, $kw);
            };
            foreach ($heavyGroups as $group) {
                $queryHasGroup = false;
                foreach ($group as $kw) {
                    if ($hasKw($queryLower, $kw)) {
                        $queryHasGroup = true;
                        break;
                    }
                }
                if ($queryHasGroup) {
                    continue;
                }
                $hit = false;
                foreach ($group as $kw) {
                    if ($hasKw($haystack, $kw)) {
                        $hit = true;
                        break;
                    }
                }
                if ($hit) {
                    $score -= 100;
                    break;
                }
            }

            // 轻惩罚词：翻唱（不阻断，仅在有原唱时排原唱后；不误伤“原唱”标签）
            $mildKeywords = array('翻唱', 'cover');
            foreach ($mildKeywords as $kw) {
                if (self::strContains($queryLower, $kw)) {
                    continue;
                }
                if (self::strContains($haystack, $kw)) {
                    $score -= 10;
                    break;
                }
            }
        }

        $normTarget = self::normalizeMatchText($targetName);
        $normName = self::normalizeMatchText($rawName);
        if ($normTarget !== '' && $normName !== '') {
            if ($normName === $normTarget) {
                $score += 50;
            } elseif (self::strContains($normName, $normTarget)) {
                $score += 25;
            }
        }

        $normTargetArtist = self::normalizeMatchText($targetArtist);
        $normArtist = self::normalizeMatchText($rawArtist);
        if ($normTargetArtist !== '' && $normArtist !== '') {
            if ($normArtist === $normTargetArtist || self::strContains($normArtist, $normTargetArtist) || self::strContains($normTargetArtist, $normArtist)) {
                $score += 30;
            }
        }

        if (trim($rawAlbum) !== '' && !self::strContains(self::toLowerUtf8($rawAlbum), '抖音')) {
            $score += 10;
        }

        return $score;
    }

    /**
     * 聚合搜索：多音源各取前 $perSource 首（每源内部先经反 DJ/Live/变速打分排序），再按轮询交错合并。
     */
    public function aggregateSearch($keyword, $perSource = 3, $filterVip = true, $excludeSource = '', $neteaseCookie = '', $targetName = '', $targetArtist = '', $filterJunk = true)
    {
        $perSource = max(1, min(5, (int)$perSource));
        $exclude = trim((string)$excludeSource);
        $scoreTargetName = trim((string)$targetName) !== '' ? (string)$targetName : (string)$keyword;
        $scoreTargetArtist = (string)$targetArtist;

        $sources = array('joox', 'netease', 'bilibili', 'kugou', 'kuwo');
        // 纯 ASCII 关键词（英文/电音等）顺带带上 Audius
        if (preg_match('/^[\x20-\x7E]+$/', (string)$keyword)) {
            $sources[] = 'audius';
        }
        if ($exclude !== '') {
            $sources = array_values(array_filter($sources, function ($s) use ($exclude) {
                return $s !== $exclude;
            }));
        }

        $buckets = array();
        foreach ($sources as $src) {
            $items = array();
            if ($src === 'netease' || $src === 'kugou') {
                $api = new \Metowolf\Meting($src);
                $api->format(true);
                if ($src === 'netease' && $neteaseCookie !== '') {
                    $api->cookie($neteaseCookie);
                }
                $raw = $api->search($keyword, array('page' => 1, 'limit' => 10));
                $decoded = json_decode((string)$raw, true);
                if (is_array($decoded)) {
                    foreach ($decoded as $song) {
                        if (!is_array($song)) continue;
                        if ($filterVip) {
                            if ($src === 'netease' && isset($song['fee']) && ($song['fee'] == 1 || $song['fee'] == 4)) {
                                continue;
                            }
                            if ($src === 'kugou' && isset($song['privilege']) && $song['privilege'] != 0) {
                                continue;
                            }
                        }
                        $items[] = $song;
                    }
                }
            } else {
                $raw = $this->search($src, $keyword, 1, 8);
                $decoded = json_decode((string)$raw, true);
                if (is_array($decoded)) {
                    $items = $decoded;
                }
            }

            if (empty($items)) {
                continue;
            }

            // 同源内先按反 DJ/Live/变速打分排序，保留最干净的前 $perSource 条
            $scored = array();
            foreach ($items as $idx => $song) {
                $scored[] = array(
                    'song' => $song,
                    'score' => self::scoreCandidate($song, $scoreTargetName, $scoreTargetArtist, $filterJunk),
                    'idx' => $idx,
                );
            }
            usort($scored, function ($a, $b) {
                if ($a['score'] !== $b['score']) {
                    return $b['score'] - $a['score'];
                }
                return $a['idx'] - $b['idx'];
            });

            $top = array();
            foreach (array_slice($scored, 0, $perSource) as $row) {
                $top[] = $row['song'];
            }
            $buckets[] = $top;
        }

        // 轮询交错合并，使每个音源的 Top1 排在最前面方便一眼对比试听
        $merged = array();
        $seen = array();
        for ($round = 0; $round < $perSource; $round++) {
            foreach ($buckets as $bucket) {
                if (!isset($bucket[$round])) continue;
                $song = $bucket[$round];
                $key = (isset($song['source']) ? $song['source'] : '') . ':' . (isset($song['id']) ? $song['id'] : '');
                if ($key === ':' || isset($seen[$key])) continue;
                $seen[$key] = true;
                $merged[] = $song;
            }
        }
        return json_encode($merged);
    }
}

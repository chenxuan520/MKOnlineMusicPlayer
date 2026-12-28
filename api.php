<?php
/**************************************************
 * MKOnlinePlayer v2.4
 * 后台音乐数据抓取模块
 * 编写：mengkun(https://mkblog.cn)
 * 时间：2018-3-11
 * 特别感谢 @metowolf 提供的 Meting.php
 *************************************************/

/************ ↓↓↓↓↓ 如果网易云音乐歌曲获取失效，请将你的 COOKIE 放到这儿 ↓↓↓↓↓ ***************/
$netease_cookie = '';
/************ ↑↑↑↑↑ 如果网易云音乐歌曲获取失效，请将你的 COOKIE 放到这儿 ↑↑↑↑↑ ***************/
/**
* cookie 获取及使用方法见
* https://github.com/mengkunsoft/MKOnlineMusicPlayer/wiki/%E7%BD%91%E6%98%93%E4%BA%91%E9%9F%B3%E4%B9%90%E9%97%AE%E9%A2%98
*
* 更多相关问题可以查阅项目 wiki
* https://github.com/mengkunsoft/MKOnlineMusicPlayer/wiki
*
* 如果还有问题，可以提交 issues
* https://github.com/mengkunsoft/MKOnlineMusicPlayer/issues
**/


define('HTTPS', true);    // 如果您的网站启用了https，请将此项置为“true”，如果你的网站未启用 https，建议将此项设置为“false”
define('DEBUG', false);      // 是否开启调试模式，正常使用时请将此项置为“false”
define('JSONP', false);      // 是否开启JSONP模式，使用远程api时请开启
define('CACHE_PATH', 'cache/');     // 文件缓存目录,请确保该目录存在且有读写权限。如无需缓存，可将此行注释掉
define('TEMP_PATH', 'temp/');       // 临时文件目录，用于存放下载的歌曲，请确保该目录存在且有读写权限。
define('MKPLAYER_PASSWORD', '123456'); // 前端入口密码（写死在服务端，修改此值即可）
define('GD_MUSIC_API', 'https://music-api.gdstudio.xyz/api.php'); // 第三方 GD 音乐台兼容 API（供 joox / gd_netease 使用）

// 搜索音源列表配置（服务端统一下发给 Web 端与 Android 服务端模式；调整顺序或 enabled 即可实时生效，无需重编客户端）
// 若根目录存在 sources.json，则优先读取 sources.json
$music_sources = array(
    array('id' => 'all',        'name' => '聚合',      'enabled' => true),
    array('id' => 'netease',    'name' => '网易云',    'enabled' => true),
    array('id' => 'tencent',    'name' => 'QQ音乐',    'enabled' => true),
    array('id' => 'joox',       'name' => 'JOOX',      'enabled' => true),
    array('id' => 'bilibili',   'name' => 'B站',       'enabled' => true),
    array('id' => 'kugou',      'name' => '酷狗',      'enabled' => true),
    array('id' => 'kuwo',       'name' => '酷我',      'enabled' => true),
    array('id' => 'audius',     'name' => 'Audius',    'enabled' => true),
    array('id' => 'gd_netease', 'name' => '网易云·GD', 'enabled' => false),
);

/*
 如果遇到程序不能正常运行，请开启调试模式，然后访问 http://你的网站/音乐播放器地址/api.php ，进入服务器运行环境检测。
 此外，开启调试模式后，程序将输出详细的运行错误信息，方便定位错误原因。

 因为调试模式下程序会输出服务器环境信息，为了您的服务器安全，正常使用时请务必关闭调试。
*/

/*****************************************************************************************************/
if(!defined('DEBUG') || DEBUG !== true) error_reporting(0); // 屏蔽服务器错误

require_once('plugns/Meting.php');
require_once('plugns/Download.php');
require_once('plugns/ExtraSources.php');

use Metowolf\Meting;
use Mxue\Download;
use MkExtra\ExtraSources;

$source = ExtraSources::sanitizeSource(getParam('source', 'netease'));  // 歌曲源
$API = new Meting($source);
$DOWNLOAD = new Download($source);
$EXTRA = new ExtraSources(
    defined('GD_MUSIC_API') ? GD_MUSIC_API : '',
    defined('CACHE_PATH') ? CACHE_PATH : ''
);

$API->format(true); // 启用格式化功能

$isHttpsReq = ((isset($_SERVER['HTTPS']) && $_SERVER['HTTPS'] === 'on')
    || (isset($_SERVER['HTTP_X_FORWARDED_PROTO']) && $_SERVER['HTTP_X_FORWARDED_PROTO'] === 'https'));
$selfApiBase = ($isHttpsReq ? 'https://' : 'http://')
    . (isset($_SERVER['HTTP_HOST']) ? $_SERVER['HTTP_HOST'] : '127.0.0.1')
    . (isset($_SERVER['SCRIPT_NAME']) ? $_SERVER['SCRIPT_NAME'] : '/api.php');

if($source == 'kugou' || $source == 'tencent' || $source == 'kuwo' || ($source == 'bilibili' && !$isHttpsReq)) {
    define('NO_HTTPS', true);        // 酷狗、QQ、酷我源不强制改写 https；HTTP 环境下保留 B 站代理流原协议
} elseif(($source == 'netease') && $netease_cookie) {
    $API->cookie($netease_cookie);    // 解决网易云 Cookie 失效
}

// 没有缓存文件夹则创建
if(defined('CACHE_PATH') && !is_dir(CACHE_PATH)) createFolders(CACHE_PATH);
// 没有临时文件夹则创建
if(defined('TEMP_PATH') && !is_dir(TEMP_PATH)) createFolders(TEMP_PATH);

$types = getParam('types');
switch($types)   // 根据请求的 Api，执行相应操作
{
    case 'sources': // 下发可用搜索音源配置（供 Web 与 Android 服务端模式动态渲染）
        $configured = $music_sources;
        if (file_exists('sources.json')) {
            $jsonSources = json_decode((string)file_get_contents('sources.json'), true);
            if (is_array($jsonSources) && !empty($jsonSources)) {
                $configured = $jsonSources;
            }
        }
        $enabledSources = array();
        foreach ($configured as $item) {
            if (!is_array($item) || empty($item['id']) || empty($item['name'])) {
                continue;
            }
            if (array_key_exists('enabled', $item) && !$item['enabled']) {
                continue;
            }
            $enabledSources[] = array(
                'id' => ExtraSources::sanitizeSource($item['id']),
                'name' => (string)$item['name'],
            );
        }
        echojson(json_encode(array('success' => true, 'sources' => $enabledSources)));
        break;
    case 'auth': // 简单密码校验（服务端写死）
        $input = getParam('password');
        $resp = array('success' => false);
        if (defined('MKPLAYER_PASSWORD') && MKPLAYER_PASSWORD !== '') {
            // 使用 hash_equals 防止时序攻击
            $resp['success'] = hash_equals(MKPLAYER_PASSWORD, $input);
            if (!$resp['success']) {
                $resp['message'] = '密码错误';
            }
        } else {
            $resp['message'] = '未配置服务端密码';
        }
        echojson(json_encode($resp));
        break;
    case 'bili_stream': // B 站音轨流代理（自动附带 Referer 与 Range 透传，仅校验 BV 号）
        $id = getParam('id');
        $EXTRA->streamBilibiliAudio($id);
        break;
    case 'url':   // 获取歌曲链接
        $id = getParam('id');  // 歌曲ID

        if (ExtraSources::isExtraSource($source)) {
            $data = $EXTRA->url($source, $id, 320, $selfApiBase);
        } else {
            $data = $API->url($id);
            if ($source === 'kugou') {
                $decoded = json_decode($data, true);
                if (!is_array($decoded) || empty($decoded['url'])) {
                    $data = json_encode($EXTRA->urlKugouFallback($id));
                }
            }
        }

        echojson($data);
        break;

    case 'pic':   // 获取封面链接
        $id = getParam('id');  // 歌曲ID

        if (ExtraSources::isExtraSource($source)) {
            $data = $EXTRA->pic($source, $id);
        } else {
            $data = $API->pic($id);
        }

        echojson($data);
        break;

    case 'lyric':       // 获取歌词
        $id = getParam('id');  // 歌曲ID
        $songName = getParam('name');
        $songArtist = getParam('artist');

        $cacheKey = md5($id . '|' . $songName . '|' . $songArtist);
        if(defined('CACHE_PATH')) {
            $cache = CACHE_PATH.$source.'_'.$types.'_'.$cacheKey.'.json';

            if(file_exists($cache)) {   // 缓存存在，则读取缓存
                $data = file_get_contents($cache);
            } else {
                if (ExtraSources::isExtraSource($source)) {
                    $data = $EXTRA->lyric($source, $id, $songName, $songArtist);
                } else {
                    $data = $API->lyric($id);
                    $dec = json_decode($data, true);
                    if ((!is_array($dec) || trim((string)(isset($dec['lyric']) ? $dec['lyric'] : '')) === '') && $songName !== '') {
                        $fb = $EXTRA->lyricLrclib($songName, $songArtist);
                        if ($fb['lyric'] !== '') {
                            $data = json_encode($fb);
                        }
                    }
                }

                // 只缓存链接获取成功的歌曲
                $decodedLrc = json_decode($data, true);
                if(is_array($decodedLrc) && !empty($decodedLrc['lyric'])) {
                    file_put_contents($cache, $data);
                }
            }
        } else {
            if (ExtraSources::isExtraSource($source)) {
                $data = $EXTRA->lyric($source, $id, $songName, $songArtist);
            } else {
                $data = $API->lyric($id);
                $dec = json_decode($data, true);
                if ((!is_array($dec) || trim((string)(isset($dec['lyric']) ? $dec['lyric'] : '')) === '') && $songName !== '') {
                    $fb = $EXTRA->lyricLrclib($songName, $songArtist);
                    if ($fb['lyric'] !== '') {
                        $data = json_encode($fb);
                    }
                }
            }
        }

        echojson($data);
        break;

    case 'userlist':    // 获取用户歌单列表
        $uid = getParam('uid');  // 用户ID

        if(defined('CACHE_PATH')) {
            $cache = CACHE_PATH.$source.'_'.$types.'_'.$uid.'.json';

            if(file_exists($cache)) {   // 缓存存在，则读取缓存
                $data = file_get_contents($cache);
            } else {
                $url= 'http://music.163.com/api/user/playlist/?offset=0&limit=1001&uid='.$uid;
                $data = file_get_contents($url);

                // 只缓存链接获取成功的用户列表
                if(isset($data) && isset(json_decode($data)->playlist)) {
                    file_put_contents($cache, $data);
                }
            }
        } else {
            $url= 'http://music.163.com/api/user/playlist/?offset=0&limit=1001&uid='.$uid;
            $data = file_get_contents($url);
        }

        echojson($data);
        break;

    case 'playlist':    // 获取歌单中的歌曲
        $id = getParam('id');  // 歌单ID

        if(defined('CACHE_PATH')) {
            $cache = CACHE_PATH.$source.'_'.$types.'_'.$id.'.json';

            if(file_exists($cache)) {   // 缓存存在，则读取缓存
                $data = file_get_contents($cache);
            } else {
                $data = $API->format(false)->playlist($id);

                // 只缓存链接获取成功的歌曲
                if(isset($data) && isset(json_decode($data)->playlist->tracks)) {
                    file_put_contents($cache, $data);
                }
            }
        } else {
            $data = $API->format(false)->playlist($id);
        }

        echojson($data);
        break;

    case 'search':  // 搜索歌曲
        $s = getParam('name');  // 歌名
        $limit = max(1, min(100, (int)getParam('count', 20)));  // 每页显示数量
        $pages = max(1, (int)getParam('pages', 1));  // 页码
        $filter_vip = getParam('filter_vip', 'true'); // 是否过滤 VIP 歌曲，默认过滤
        $filter_junk = getParam('filter_junk', 'true') !== 'false'; // 是否降权过滤 DJ / Live / 变速 / 伴奏，默认开启

        if ($source === 'all') {
            if ($pages > 1 || $s === '') {
                echojson('[]');
                break;
            }
            $excludeSource = getParam('exclude_source');
            if ($excludeSource !== '') {
                $excludeSource = ExtraSources::sanitizeSource($excludeSource);
            }
            $perSource = max(1, min(5, (int)getParam('per_source', 3)));
            $targetName = getParam('target_name');
            $targetArtist = getParam('target_artist');
            $aggCacheKey = md5($s . '|' . $perSource . '|' . $filter_vip . '|' . ($filter_junk ? '1' : '0') . '|' . $excludeSource . '|' . $targetName . '|' . $targetArtist);
            if (defined('CACHE_PATH')) {
                $cache = CACHE_PATH . 'all_search_' . $aggCacheKey . '.json';
                if (file_exists($cache)) {
                    $data = file_get_contents($cache);
                } else {
                    $data = $EXTRA->aggregateSearch($s, $perSource, $filter_vip === 'true', $excludeSource, $netease_cookie, $targetName, $targetArtist, $filter_junk);
                    $decodedAgg = json_decode($data, true);
                    if (is_array($decodedAgg) && count($decodedAgg) > 0) {
                        file_put_contents($cache, $data);
                    }
                }
            } else {
                $data = $EXTRA->aggregateSearch($s, $perSource, $filter_vip === 'true', $excludeSource, $netease_cookie, $targetName, $targetArtist, $filter_junk);
            }
            echojson($data);
            break;
        }

        if(defined('CACHE_PATH')) {
            $cache = CACHE_PATH.$source.'_'.$types.'_'.md5($s).'_'.$pages.'_'.$limit.'.json';
            
            if(file_exists($cache)) {   // 缓存存在，则读取缓存
                $data = file_get_contents($cache);
            } else {
                if (ExtraSources::isExtraSource($source) || $source === 'tencent') {
                    $data = $EXTRA->search($source, $s, $pages, $limit);
                } else {
                    $data = $API->search($s, [
                        'page' => $pages,
                        'limit' => $limit
                    ]);
                }

                // 只缓存非空且合法的搜索结果
                $decodedSearch = json_decode($data, true);
                if(is_array($decodedSearch) && count($decodedSearch) > 0) {
                    file_put_contents($cache, $data);
                }
            }
        } else {
            if (ExtraSources::isExtraSource($source) || $source === 'tencent') {
                $data = $EXTRA->search($source, $s, $pages, $limit);
            } else {
                $data = $API->search($s, [
                    'page' => $pages,
                    'limit' => $limit
                ]);
            }
        }

        // 根据付费标识过滤歌曲
        if ($filter_vip === 'true') {
            $song_list = json_decode($data, true);
            if (is_array($song_list)) {
                $filtered_list = array_values(array_filter($song_list, function($song) {
                    if (isset($song['source'])) {
                        switch ($song['source']) {
                            case 'netease':
                                // fee=1 是 VIP, fee=4 是付费专辑.
                                return isset($song['fee']) && $song['fee'] != 1 && $song['fee'] != 4;
                            case 'tencent':
                                // pay.pay_play=1 或 payplay=1 表示需要付费
                                if (isset($song['pay']['pay_play'])) {
                                    return $song['pay']['pay_play'] != 1;
                                }
                                if (isset($song['pay']['payplay'])) {
                                    return $song['pay']['payplay'] != 1;
                                }
                                return true;
                            case 'kugou':
                                // privilege=0 是可播放
                                return !isset($song['privilege']) || $song['privilege'] == 0;
                            default:
                                // 对于其他未知来源，暂时默认放行
                                return true;
                        }
                    }
                    return true;
                }));
                $data = json_encode($filtered_list);
            }
        }

        echojson($data);
        break;

    case 'comments':  // 获取评论
        $id = getParam('id');  // 歌曲id
        $limit = max(1, min(100, (int)getParam('count', 50)));  // 每页显示数量
        $pages = max(1, (int)getParam('pages', 1));  // 页码

        if (ExtraSources::isExtraSource($source) && $source !== 'gd_netease') {
            echojson(json_encode(array('hot_comment' => array(), 'comment' => array())));
            break;
        }
        $commentApi = ($source === 'gd_netease') ? (new Meting('netease'))->format(true) : $API;
        if ($source === 'gd_netease' && $netease_cookie) {
            $commentApi->cookie($netease_cookie);
        }

        if(defined('CACHE_PATH')) {
            $cache = CACHE_PATH.$source.'_'.$types.'_'.md5($id).'_'.$pages.'_'.$limit.'.json';

            if(file_exists($cache)) {   // 缓存存在，则读取缓存
                $data = file_get_contents($cache);
            } else {
                $data = $commentApi->comments($id, [
                    'page' => $pages,
                    'limit' => $limit
                ]);

                // 只缓存链接获取成功的歌曲
                if(isset($data) && (isset(json_decode($data)->hot_comment) || isset(json_decode($data)->comment))) {
                    file_put_contents($cache, $data);
                }
            }
        } else {
            $data = $commentApi->comments($id, [
                'page'  => $pages,
                'limit' => $limit
            ]);
        }

        echojson($data);
        break;

    case 'download':    // 下载歌曲
        $url = getParam('url');
        $name = getParam('name');
        $artist = getParam('artist');

        // B 站流代理链接在容器内直接解析真实 CDN 地址下载，避免容器内自环访问与 SSRF 拦截
        if (strpos($url, 'types=bili_stream') !== false) {
            $parsedUrl = parse_url($url);
            $qParams = array();
            if (isset($parsedUrl['query'])) {
                parse_str($parsedUrl['query'], $qParams);
            }
            $directBili = !empty($qParams['id']) ? $EXTRA->resolveBilibiliAudioUrl($qParams['id']) : '';
            if ($directBili === '') {
                echojson($DOWNLOAD->echojson(null, 'B站音轨解析失败'));
                break;
            }
            $url = $directBili;
            $DOWNLOAD = new Download('bilibili');
        }

        $data = $DOWNLOAD->download($url, $name, $artist);

        if (DEBUG) {
            // 在调试模式下，打印出文件路径和下载 URL
            $filepath_debug = dirname(dirname(__FILE__)).'/temp/'.$source.'/'.$name.$artist.'.mp3';
            $protocol_debug = ((isset($_SERVER['HTTPS']) && $_SERVER['HTTPS'] == 'on') || (isset($_SERVER['HTTP_X_FORWARDED_PROTO']) && $_SERVER['HTTP_X_FORWARDED_PROTO'] == 'https')) ? 'https://' : 'http://';
            $downpath_debug = $protocol_debug.$_SERVER['HTTP_HOST'].'/temp/'.$source.'/'.$name.$artist.'.mp3';
            error_log("Download filepath: " . $filepath_debug);
            error_log("Download URL: " . $downpath_debug);
            error_log("Download result: " . $data);
        }

        echojson($data);
        break;

    case 'cache':
        $minute = getParam('minute', 2);   // 删除几分钟之前的文件，默认为 2 分钟
        $target_path = getParam('target_path', CACHE_PATH); // 目标目录，默认为 CACHE_PATH
        $file_ext = getParam('file_ext', 'json'); // 文件扩展名，默认为 json

        date_default_timezone_set('Asia/Shanghai'); // 如果时区不同请自行设置时区

        // 确保目标目录存在且可读写
        if (!is_dir($target_path)) {
            echojson(json_encode(array('code' => 0, 'msg' => '目标目录不存在或不可访问。')));
            break;
        }

        $data = array();
        $iterator = new RecursiveIteratorIterator(
            new RecursiveDirectoryIterator($target_path, RecursiveDirectoryIterator::SKIP_DOTS),
            RecursiveIteratorIterator::CHILD_FIRST
        );

        foreach ($iterator as $fileinfo) {
            if ($fileinfo->isFile() && $fileinfo->getExtension() === $file_ext) {
                $filePath = $fileinfo->getPathname();
                if (strtotime('+'.$minute.' minute', $fileinfo->getMTime()) <= time()) {
                    $filetime = date('Y-m-d H:i:s', $fileinfo->getMTime());
                    if (unlink($filePath)) {
                        array_push($data, array(
                            'msg' => '删除成功。',
                            'time' => $filetime,
                            'file' => $filePath,
                        ));
                    } else {
                        array_push($data, array(
                            'msg' => '删除失败，请检查文件权限或其他问题。',
                            'time' => $filetime,
                            'file' => $filePath,
                        ));
                    }
                }
            }
        }

        echojson(json_encode($data));
        break;

    case 'collections':
        $action = getParam('action'); // add, remove, list, check, reorder
        $id = getParam('id');        // song id
        $source = getParam('source'); // song source
        $name = getParam('name');    // song name
        $artist = getParam('artist'); // song artist
        $album = getParam('album');  // song album
        $pic = getParam('pic');      // song pic
        $url_id = getParam('url_id'); // song url_id
        $pic_id = getParam('pic_id'); // song pic_id
        $lyric_id = getParam('lyric_id'); // song lyric_id

        $collectionFile = 'collections/collections.json';
        $removedFile = 'collections/removed.json';   // 因失效被移除的歌曲记录（供查看/恢复/清空）


        // Ensure collections directory exists with proper permissions for Docker environment
        if (!is_dir('collections')) {
            // Try to create directory with 0777 permissions to ensure it's writable in Docker
            if (!mkdir('collections', 0777, true)) {
                $response = array('success' => false, 'message' => '无法创建收藏目录，请确保项目根目录具有写入权限 (chmod 777)');
                echo json_encode($response);
                exit();
            }
        } elseif (!is_writable('collections')) {
            // If directory exists but is not writable, try to make it writable
            if (!chmod('collections', 0777)) {
                $response = array('success' => false, 'message' => '收藏目录不可写，请确保项目根目录具有写入权限 (chmod 777)');
                echo json_encode($response);
                exit();
            }
        }

        // Load existing collections
        $collections = array();
        if (file_exists($collectionFile)) {
            $collections = json_decode(file_get_contents($collectionFile), true);
            if (!$collections) {
                $collections = array();
            }
        }

        $response = array();

        switch($action) {
            case 'add':
                // Check if song already exists in collections
                $exists = false;
                foreach($collections as $key => $song) {
                    if ($song['id'] == $id && $song['source'] == $source) {
                        $exists = true;
                        break;
                    }
                }

                if (!$exists) {
                    $newSong = array(
                        'id' => $id,
                        'name' => $name,
                        'artist' => $artist,
                        'album' => $album,
                        'source' => $source,
                        'url_id' => $url_id,
                        'pic_id' => $pic_id,
                        'lyric_id' => $lyric_id,
                        'pic' => $pic
                    );
                    array_push($collections, $newSong);
                    file_put_contents($collectionFile, json_encode($collections));
                    $response = array('success' => true, 'message' => '歌曲已收藏');
                } else {
                    $response = array('success' => false, 'message' => '歌曲已收藏');
                }
                break;

            case 'remove':
                $reason = getParam('reason');    // 移除原因：failed = 因失效被一键清除（写入清除记录）
                $songRemoved = false;
                $removedSong = null;
                foreach($collections as $key => $song) {
                    if ($song['id'] == $id && $song['source'] == $source) {
                        $removedSong = $song;    // 先留存完整信息，删除成功后写入清除记录
                        array_splice($collections, $key, 1);
                        $songRemoved = true;
                        break;
                    }
                }

                if ($songRemoved) {
                    file_put_contents($collectionFile, json_encode($collections));

                    // 因失效被清除的歌写入清除记录（同 id+source 去重，保留最新一条）
                    if ($reason === 'failed' && $removedSong) {
                        $removedList = array();
                        if (file_exists($removedFile)) {
                            $removedList = json_decode(file_get_contents($removedFile), true);
                            if (!is_array($removedList)) $removedList = array();
                        }
                        foreach($removedList as $k => $s) {
                            if ($s['id'] == $id && $s['source'] == $source) {
                                array_splice($removedList, $k, 1);
                                break;
                            }
                        }
                        $removedSong['removed_at'] = time();
                        array_push($removedList, $removedSong);
                        file_put_contents($removedFile, json_encode($removedList));
                    }

                    $response = array('success' => true, 'message' => '歌曲已取消收藏');
                } else {
                    $response = array('success' => false, 'message' => '歌曲不在收藏列表中');
                }
                break;

            case 'list':
                // 文件序为“追加=最早在前”，返回时反转为最新在前（时间倒序），App/Web 共用
                $response = array('success' => true, 'collections' => array_reverse($collections));
                break;

            case 'check':
                $isCollected = false;
                foreach($collections as $song) {
                    if ($song['id'] == $id && $song['source'] == $source) {
                        $isCollected = true;
                        break;
                    }
                }
                $response = array('success' => true, 'collected' => $isCollected);
                break;

            case 'reorder':
                // 重新排序收藏列表
                $reorderedCollections = getParam('collections', null);
                if ($reorderedCollections !== null) {
                    $reorderedCollections = json_decode($reorderedCollections, true);
                    if (is_array($reorderedCollections)) {
                        // 验证传入的收藏列表与现有收藏列表包含相同的歌曲
                        $existingIds = array();
                        foreach($collections as $song) {
                            $existingIds[] = $song['id'] . '_' . $song['source'];
                        }

                        $newIds = array();
                        foreach($reorderedCollections as $song) {
                            $newIds[] = $song['id'] . '_' . $song['source'];
                        }

                        // 检查两个数组是否包含相同的歌曲
                        sort($existingIds);
                        sort($newIds);

                        if ($existingIds === $newIds) {
                            // 客户端发来的是“显示序”（最新在前），落盘前反转回文件序（最早在前），
                            // 保持与 list 的 array_reverse 读写对称，用户手动排序不会被翻转
                            file_put_contents($collectionFile, json_encode(array_reverse($reorderedCollections)));
                            $response = array('success' => true, 'message' => '收藏列表排序已保存');
                        } else {
                            $response = array('success' => false, 'message' => '排序数据不一致');
                        }
                    } else {
                        $response = array('success' => false, 'message' => '排序数据格式错误');
                    }
                } else {
                    $response = array('success' => false, 'message' => '缺少排序数据');
                }
                break;

            case 'removed_list':    // 查看因失效被清除的歌曲记录（最新在前）
                $removedList = array();
                if (file_exists($removedFile)) {
                    $removedList = json_decode(file_get_contents($removedFile), true);
                    if (!is_array($removedList)) $removedList = array();
                }
                $response = array('success' => true, 'removed' => array_reverse($removedList));
                break;

            case 'removed_add':  // 补写清除记录（普通取消收藏后，前端探活确认失效时调用）
                // 仍在收藏中的不记录（避免“取消后马上重新收藏”的竞态写入无用记录）
                $inCollection = false;
                foreach($collections as $song) {
                    if ($song['id'] == $id && $song['source'] == $source) {
                        $inCollection = true;
                        break;
                    }
                }
                if ($inCollection) {
                    $response = array('success' => true, 'message' => '歌曲仍在收藏中，跳过记录');
                    break;
                }

                $removedList = array();
                if (file_exists($removedFile)) {
                    $removedList = json_decode(file_get_contents($removedFile), true);
                    if (!is_array($removedList)) $removedList = array();
                }
                // 同 id+source 去重后追加（刷新时间戳），与 remove+reason=failed 的记录口径一致
                foreach($removedList as $k => $s) {
                    if ($s['id'] == $id && $s['source'] == $source) {
                        array_splice($removedList, $k, 1);
                        break;
                    }
                }
                array_push($removedList, array(
                    'id' => $id,
                    'name' => $name,
                    'artist' => $artist,
                    'album' => $album,
                    'source' => $source,
                    'url_id' => $url_id,
                    'pic_id' => $pic_id,
                    'lyric_id' => $lyric_id,
                    'pic' => $pic,
                    'removed_at' => time()
                ));
                file_put_contents($removedFile, json_encode($removedList));
                $response = array('success' => true, 'message' => '已写入清除记录');
                break;

            case 'removed_clear':   // 清空清除记录（不影响收藏本身）
                file_put_contents($removedFile, json_encode(array()));
                $response = array('success' => true, 'message' => '清除记录已清空');
                break;

            case 'removed_remove':  // 删除单条清除记录（不恢复到收藏）
                $removedList = array();
                if (file_exists($removedFile)) {
                    $removedList = json_decode(file_get_contents($removedFile), true);
                    if (!is_array($removedList)) $removedList = array();
                }
                $recordRemoved = false;
                foreach($removedList as $key => $song) {
                    if ($song['id'] == $id && $song['source'] == $source) {
                        array_splice($removedList, $key, 1);
                        $recordRemoved = true;
                        break;
                    }
                }
                if ($recordRemoved) {
                    file_put_contents($removedFile, json_encode($removedList));
                    $response = array('success' => true, 'message' => '记录已删除');
                } else {
                    $response = array('success' => false, 'message' => '记录中不存在该歌曲');
                }
                break;

            case 'removed_restore': // 从清除记录恢复歌曲到收藏（并删除该条记录）
                $removedList = array();
                if (file_exists($removedFile)) {
                    $removedList = json_decode(file_get_contents($removedFile), true);
                    if (!is_array($removedList)) $removedList = array();
                }
                $restoreSong = null;
                foreach($removedList as $key => $song) {
                    if ($song['id'] == $id && $song['source'] == $source) {
                        $restoreSong = $song;
                        array_splice($removedList, $key, 1);
                        break;
                    }
                }
                if ($restoreSong === null) {
                    $response = array('success' => false, 'message' => '记录中不存在该歌曲');
                    break;
                }

                // 恢复写入前去掉记录用的时间戳字段
                unset($restoreSong['removed_at']);

                // 若收藏中已存在（比如手动重新收藏过），跳过写入，只清记录
                $exists = false;
                foreach($collections as $song) {
                    if ($song['id'] == $id && $song['source'] == $source) {
                        $exists = true;
                        break;
                    }
                }
                if (!$exists) {
                    array_push($collections, $restoreSong);
                    file_put_contents($collectionFile, json_encode($collections));
                }
                file_put_contents($removedFile, json_encode($removedList));

                $response = array('success' => true, 'message' => $exists ? '歌曲已在收藏中，已删除该记录' : '已恢复到收藏');
                break;

            case 'replace': // 原位替换失效歌曲（不打乱收藏顺序，旧歌归档到 removed.json；也支持从失效记录替换并重新收藏）
                $old_id = getParam('old_id');
                $raw_old_source = getParam('old_source');
                $raw_new_source = getParam('source');
                $from_removed = getParam('from_removed') === '1';

                if ($id === '' || $raw_new_source === '' || $old_id === '' || $raw_old_source === '') {
                    $response = array('success' => false, 'message' => '替换参数不完整');
                    break;
                }
                $old_source = ExtraSources::sanitizeSource($raw_old_source);

                $newSong = array(
                    'id' => $id,
                    'name' => $name,
                    'artist' => $artist,
                    'album' => $album,
                    'source' => $source,
                    'url_id' => $url_id !== '' ? $url_id : $id,
                    'pic_id' => $pic_id,
                    'lyric_id' => $lyric_id !== '' ? $lyric_id : $id,
                    'pic' => $pic
                );

                $removedList = array();
                if (file_exists($removedFile)) {
                    $removedList = json_decode(file_get_contents($removedFile), true);
                    if (!is_array($removedList)) $removedList = array();
                }

                // 检查新歌是否已在收藏中
                $newExistsIdx = -1;
                foreach ($collections as $k => $sItem) {
                    if ((string)$sItem['id'] === (string)$id && (string)$sItem['source'] === (string)$source) {
                        $newExistsIdx = $k;
                        break;
                    }
                }

                if ($from_removed) {
                    // 从失效清除记录替换：加入收藏（去重）并删除该条清除记录
                    if ($newExistsIdx < 0) {
                        array_push($collections, $newSong);
                        file_put_contents($collectionFile, json_encode($collections));
                    }
                    foreach ($removedList as $k => $rItem) {
                        if ((string)$rItem['id'] === (string)$old_id && (string)$rItem['source'] === (string)$old_source) {
                            array_splice($removedList, $k, 1);
                            break;
                        }
                    }
                    file_put_contents($removedFile, json_encode($removedList));
                    $response = array('success' => true, 'message' => $newExistsIdx >= 0 ? '新音源已在收藏中，已清理原失效记录' : '已替换为新音源并加入收藏');
                } else {
                    // 从收藏列表原位替换：保持顺序，把旧失效歌写入 removed.json 兜底
                    $oldIdx = -1;
                    $oldSong = null;
                    foreach ($collections as $k => $sItem) {
                        if ((string)$sItem['id'] === (string)$old_id && (string)$sItem['source'] === (string)$old_source) {
                            $oldIdx = $k;
                            $oldSong = $sItem;
                            break;
                        }
                    }
                    if ($oldIdx < 0) {
                        // 旧歌已不在收藏中，直接追加新歌
                        if ($newExistsIdx < 0) {
                            array_push($collections, $newSong);
                            file_put_contents($collectionFile, json_encode($collections));
                        }
                        $response = array('success' => true, 'message' => '已将新音源加入收藏');
                    } else {
                        if ($newExistsIdx >= 0 && $newExistsIdx !== $oldIdx) {
                            // 新歌已在收藏其他位置，移除旧失效条目即可
                            array_splice($collections, $oldIdx, 1);
                        } else {
                            // 原位替换，保留原收藏顺序
                            $collections[$oldIdx] = $newSong;
                        }
                        file_put_contents($collectionFile, json_encode($collections));

                        // 旧失效歌归档至 removed.json（同 id+source 去重）
                        if ($oldSong !== null && !((string)$old_id === (string)$id && (string)$old_source === (string)$source)) {
                            foreach ($removedList as $k => $rItem) {
                                if ((string)$rItem['id'] === (string)$old_id && (string)$rItem['source'] === (string)$old_source) {
                                    array_splice($removedList, $k, 1);
                                    break;
                                }
                            }
                            $oldSong['removed_at'] = time();
                            array_push($removedList, $oldSong);
                            file_put_contents($removedFile, json_encode($removedList));
                        }
                        $response = array('success' => true, 'message' => '已原位替换为新音源');
                    }
                }
                break;

            default:
                $response = array('success' => false, 'message' => 'Invalid action');
        }

        echojson(json_encode($response));
        break;

    default:
        echo '<!doctype html><html><head><meta charset="utf-8"><title>信息</title><style>* {font-family: microsoft yahei}</style></head><body> <h2>MKOnlinePlayer</h2><h3>Github: https://github.com/mengkunsoft/MKOnlineMusicPlayer</h3><br>';
        if(!defined('DEBUG') || DEBUG !== true) {   // 非调试模式
            echo '<p>Api 调试模式已关闭</p>';
        } else {
            echo '<p><font color="red">您已开启 Api 调试功能，正常使用时请在 api.php 中关闭该选项！</font></p><br>';

            echo '<p>PHP 版本：'.phpversion().' （本程序要求 PHP 5.4+）</p><br>';

            echo '<p>服务器函数检查</p>';
            echo '<p>curl_exec: '.checkfunc('curl_exec',true).' （用于获取音乐数据）</p>';
            echo '<p>file_get_contents: '.checkfunc('file_get_contents',true).' （用于获取音乐数据）</p>';
            echo '<p>json_decode: '.checkfunc('json_decode',true).' （用于后台数据格式化）</p>';
            echo '<p>hex2bin: '.checkfunc('hex2bin',true).' （用于数据解析）</p>';
            echo '<p>openssl_encrypt: '.checkfunc('openssl_encrypt',true).' （用于数据解析）</p>';
        }

        echo '</body></html>';
}

/**
 * 创建多层文件夹
 * @param $dir 路径
 */
function createFolders($dir) {
    return is_dir($dir) or (createFolders(dirname($dir)) and mkdir($dir, 0777));
}

/**
 * 检测服务器函数支持情况
 * @param $f 函数名
 * @param $m 是否为必须函数
 * @return
 */
function checkfunc($f,$m = false) {
	if (function_exists($f)) {
		return '<font color="green">可用</font>';
	} else {
		if ($m == false) {
			return '<font color="black">不支持</font>';
		} else {
			return '<font color="red">不支持</font>';
		}
	}
}

/**
 * 获取GET或POST过来的参数
 * @param $key 键值
 * @param $default 默认值
 * @return 获取到的内容（没有则为默认值）
 */
function getParam($key, $default='')
{
    return trim($key && is_string($key) ? (isset($_POST[$key]) ? $_POST[$key] : (isset($_GET[$key]) ? $_GET[$key] : $default)) : $default);
}

/**
 * 输出一个json或jsonp格式的内容
 * @param $data 数组内容
 */
function echojson($data)    //json和jsonp通用
{
    header('Content-type: application/json');
    $callback = getParam('callback');

    if(defined('HTTPS') && HTTPS === true && !defined('NO_HTTPS')) {    // 替换链接为 https
        $data = str_replace('http:\/\/', 'https:\/\/', $data);
        $data = str_replace('http://', 'https://', $data);
    }

    if(defined('JSONP') && JSONP === true && $callback) //输出jsonp格式
    {
        die(htmlspecialchars($callback).'('.$data.')');
    } else {
        die($data);
    }
}

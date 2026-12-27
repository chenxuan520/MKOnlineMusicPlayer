<?php

namespace Mxue;

class Download
{
    public $source;

    public function __construct($source)
    {
        $this->source = $source;
    }

    public function echojson ($downpath, $msg = '')
    {
        if ($downpath) {
            return json_encode(array(
                'code' => 1,
                'url' => $downpath,
                'msg' => '歌曲url获取成功'
            ));
        } else {
            return json_encode(array(
                'code' => 0,
                'url' => '',
                'msg' => $msg
            ));
        }
    }

    /** 仅放行公网 HTTP(S) URL，阻断回环/私有网段/云元数据地址（防 SSRF）。 */
    private function isPublicHttpUrl($url)
    {
        $parts = parse_url($url);
        if (!is_array($parts) || empty($parts['scheme']) || empty($parts['host'])) {
            return false;
        }
        $scheme = strtolower($parts['scheme']);
        if ($scheme !== 'http' && $scheme !== 'https') {
            return false;
        }
        $host = trim(strtolower($parts['host']), '[]');
        if ($host === '' || $host === 'localhost' || substr($host, -6) === '.local') {
            return false;
        }
        if (filter_var($host, FILTER_VALIDATE_IP)) {
            return filter_var($host, FILTER_VALIDATE_IP, FILTER_FLAG_NO_PRIV_RANGE | FILTER_FLAG_NO_RES_RANGE) !== false;
        }
        $ips = array();
        $aRecords = @dns_get_record($host, DNS_A);
        if (is_array($aRecords)) {
            foreach ($aRecords as $rec) {
                if (!empty($rec['ip'])) $ips[] = $rec['ip'];
            }
        }
        $aaaaRecords = @dns_get_record($host, DNS_AAAA);
        if (is_array($aaaaRecords)) {
            foreach ($aaaaRecords as $rec) {
                if (!empty($rec['ipv6'])) $ips[] = $rec['ipv6'];
            }
        }
        if (empty($ips)) {
            $fallbackIp = @gethostbyname($host);
            if ($fallbackIp && $fallbackIp !== $host) {
                $ips[] = $fallbackIp;
            }
        }
        if (empty($ips)) {
            return false;
        }
        foreach ($ips as $ip) {
            if (filter_var($ip, FILTER_VALIDATE_IP, FILTER_FLAG_NO_PRIV_RANGE | FILTER_FLAG_NO_RES_RANGE) === false) {
                return false;
            }
        }
        return true;
    }

    public function curl ($url, $destination)
    {
        $currentUrl = trim((string)$url);
        $maxRedirects = 3;
        $data = false;
        $status = 0;

        for ($hop = 0; $hop <= $maxRedirects; $hop++) {
            if (!$this->isPublicHttpUrl($currentUrl)) {
                return false;
            }
            $curl = curl_init();
            curl_setopt($curl, CURLOPT_URL, $currentUrl);
            curl_setopt($curl, CURLOPT_TIMEOUT, 30);
            curl_setopt($curl, CURLOPT_FOLLOWLOCATION, false);
            curl_setopt($curl, CURLOPT_PROTOCOLS, CURLPROTO_HTTP | CURLPROTO_HTTPS);
            curl_setopt($curl, CURLOPT_ENCODING, 'gzip');
            curl_setopt($curl, CURLOPT_RETURNTRANSFER, 1);
            curl_setopt($curl, CURLOPT_CONNECTTIMEOUT, 10);
            curl_setopt($curl, CURLOPT_SSL_VERIFYPEER, false);
            curl_setopt($curl, CURLOPT_SSL_VERIFYHOST, false);
            $isBili = ($this->source === 'bilibili' || stripos($currentUrl, 'bilivideo') !== false);
            curl_setopt(
                $curl,
                CURLOPT_USERAGENT,
                $isBili
                    ? 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36'
                    : 'Mozilla/5.0 (iPhone; CPU iPhone OS 11_0 like Mac OS X) AppleWebKit/604.1.38 (KHTML, like Gecko) Version/11.0 Mobile/15A372 Safari/604.1'
            );
            if ($isBili) {
                curl_setopt($curl, CURLOPT_HTTPHEADER, array('Referer: https://www.bilibili.com/'));
            }
            $location = '';
            curl_setopt($curl, CURLOPT_HEADERFUNCTION, function ($ch, $line) use (&$location) {
                if (stripos($line, 'Location:') === 0) {
                    $location = trim(substr($line, 9));
                }
                return strlen($line);
            });
            $data = curl_exec($curl);
            $status = (int)curl_getinfo($curl, CURLINFO_HTTP_CODE);
            curl_close($curl);

            if (in_array($status, array(301, 302, 303, 307, 308), true) && $location !== '') {
                if (strpos($location, '//') === 0) {
                    $scheme = parse_url($currentUrl, PHP_URL_SCHEME);
                    $location = ($scheme ? $scheme : 'https') . ':' . $location;
                }
                $currentUrl = $location;
                continue;
            }
            break;
        }

        if ($status < 200 || $status >= 300 || !$data) {
            return false;
        }
        $dir = dirname($destination);
        if (!is_dir($dir)) {
            @mkdir($dir, 0777, true);
        }
        $file = @fopen($destination, 'w+');
        if (!$file) {
            return false;
        }
        fwrite($file, $data);
        fclose($file);
        return true;
    }

    public function download ($url, $name, $artist)
    {
        if (!$url) {
            return $this->echojson(null, '歌曲url有误');
        } else if (!$name) {
            return $this->echojson(null, '歌曲名称有误');
        }

        // $_POST/$_GET 已由 PHP 完成 URL 解码，不再二次 urldecode 避免破坏签名参数中的 %2B/%25
        $url = trim((string)$url);
        $safeName = trim(preg_replace('/[\x00-\x1f\x7f\\\\\/:*?"<>|]/', '_', (string)$name));
        if ($safeName === '' || $safeName === '.' || $safeName === '..') {
            $safeName = 'song';
        }
        $safeArtist = trim(preg_replace('/[\x00-\x1f\x7f\\\\\/:*?"<>|]/', '_', (string)$artist));
        $artistSuffix = $safeArtist !== '' ? ' - '.$safeArtist : '';
        $source = preg_replace('/[^a-zA-Z0-9_-]/', '', (string)$this->source);
        if ($source === '') $source = 'netease';
        $ext = ($source === 'bilibili') ? '.m4a' : '.mp3';

        $protocol = ((isset($_SERVER['HTTPS']) && $_SERVER['HTTPS'] == 'on') || (isset($_SERVER['HTTP_X_FORWARDED_PROTO']) && $_SERVER['HTTP_X_FORWARDED_PROTO'] == 'https')) ? 'https://' : 'http://';
        $filename = $safeName.$artistSuffix.$ext;
        $filepath = dirname(dirname(__FILE__)).'/temp/'.$source.'/'.$filename;
        $downpath = $protocol.$_SERVER['HTTP_HOST'].'/temp/'.$source.'/'.rawurlencode($filename);
        
        if (file_exists($filepath)) {
            return $this->echojson($downpath);
        } else {
            $curl_status = $this->curl($url, $filepath);
            if ($curl_status) {
                return $this->echojson($downpath);
            } else {
                return $this->echojson(null, '歌曲url获取失败');
            }
        }
    }
}
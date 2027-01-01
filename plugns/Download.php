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

    /** 校验单个 IPv4/IPv6 是否为公网地址（PHP 7.4 下显式拦 IPv4-mapped IPv6 与 CGNAT 100.64.0.0/10）。 */
    private function isPublicIp($ip)
    {
        $ip = trim((string)$ip);
        if (filter_var($ip, FILTER_VALIDATE_IP, FILTER_FLAG_IPV4)) {
            if (filter_var($ip, FILTER_VALIDATE_IP, FILTER_FLAG_IPV4 | FILTER_FLAG_NO_PRIV_RANGE | FILTER_FLAG_NO_RES_RANGE) === false) {
                return false;
            }
            // 额外拦截 CGNAT 100.64.0.0/10
            $long = ip2long($ip);
            if ($long === false || ($long & 0xFFC00000) === 0x64400000) {
                return false;
            }
            return true;
        }
        if (filter_var($ip, FILTER_VALIDATE_IP, FILTER_FLAG_IPV6)) {
            $packed = @inet_pton($ip);
            if ($packed === false || strlen($packed) !== 16) {
                return false;
            }
            // 拦截 IPv4-mapped (::ffff:0:0/96)、IPv4-compatible (::/96)、NAT64 (64:ff9b::/96)
            $prefix12 = substr($packed, 0, 12);
            if ($prefix12 === "\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\xff\xff"
                || $prefix12 === "\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00\x00"
                || $prefix12 === "\x00\x64\xff\x9b\x00\x00\x00\x00\x00\x00\x00\x00"
            ) {
                $v4 = @inet_ntop(substr($packed, 12, 4));
                return $v4 ? $this->isPublicIp($v4) : false;
            }
            // 拦截 ULA fc00::/7、Link-local fe80::/10、Multicast ff00::/8
            $b0 = ord($packed[0]);
            $b1 = ord($packed[1]);
            if (($b0 & 0xFE) === 0xFC || ($b0 === 0xFE && ($b1 & 0xC0) === 0x80) || $b0 === 0xFF) {
                return false;
            }
            return filter_var($ip, FILTER_VALIDATE_IP, FILTER_FLAG_IPV6 | FILTER_FLAG_NO_PRIV_RANGE | FILTER_FLAG_NO_RES_RANGE) !== false;
        }
        return false;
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
        $host = rtrim(trim(strtolower($parts['host']), '[]'), '.');
        if ($host === '' || $host === 'localhost' || substr($host, -10) === '.localhost' || substr($host, -6) === '.local' || substr($host, -9) === '.internal') {
            return false;
        }
        if (filter_var($host, FILTER_VALIDATE_IP)) {
            return $this->isPublicIp($host);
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
            if (!$this->isPublicIp($ip)) {
                return false;
            }
        }
        return true;
    }

    public function curl ($url, $destination)
    {
        $currentUrl = trim((string)$url);
        $maxRedirects = 3;
        $maxBytes = 52428800; // 硬上限 50MB，含 chunked 流防 OOM
        $dir = dirname($destination);
        if (!is_dir($dir)) {
            @mkdir($dir, 0777, true);
        }
        $tmpFile = $destination . '.tmp.' . getmypid() . '.' . mt_rand(1000, 9999);
        $status = 0;
        $written = 0;
        $overflow = false;

        for ($hop = 0; $hop <= $maxRedirects; $hop++) {
            if (!$this->isPublicHttpUrl($currentUrl)) {
                @unlink($tmpFile);
                return false;
            }
            $fp = @fopen($tmpFile, 'wb');
            if (!$fp) {
                return false;
            }
            $written = 0;
            $overflow = false;
            $location = '';

            $curl = curl_init();
            curl_setopt($curl, CURLOPT_URL, $currentUrl);
            curl_setopt($curl, CURLOPT_TIMEOUT, 30);
            curl_setopt($curl, CURLOPT_MAXFILESIZE, $maxBytes);
            curl_setopt($curl, CURLOPT_FOLLOWLOCATION, false);
            curl_setopt($curl, CURLOPT_PROTOCOLS, CURLPROTO_HTTP | CURLPROTO_HTTPS);
            curl_setopt($curl, CURLOPT_ENCODING, 'gzip');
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
            curl_setopt($curl, CURLOPT_HEADERFUNCTION, function ($ch, $line) use (&$location) {
                if (stripos($line, 'Location:') === 0) {
                    $location = trim(substr($line, 9));
                }
                return strlen($line);
            });
            curl_setopt($curl, CURLOPT_WRITEFUNCTION, function ($ch, $chunk) use ($fp, $maxBytes, &$written, &$overflow) {
                $len = strlen($chunk);
                if ($written + $len > $maxBytes) {
                    $overflow = true;
                    return 0; // 超过 50MB 立即中止传输，彻底防 chunked OOM
                }
                $ok = fwrite($fp, $chunk);
                if ($ok === false) {
                    return 0;
                }
                $written += $ok;
                return $ok;
            });
            $execOk = curl_exec($curl);
            $status = (int)curl_getinfo($curl, CURLINFO_HTTP_CODE);
            curl_close($curl);
            fclose($fp);

            if (in_array($status, array(301, 302, 303, 307, 308), true) && $location !== '') {
                @unlink($tmpFile);
                if (strpos($location, '//') === 0) {
                    $scheme = parse_url($currentUrl, PHP_URL_SCHEME);
                    $location = ($scheme ? $scheme : 'https') . ':' . $location;
                } elseif (strpos($location, '/') === 0) {
                    $parts = parse_url($currentUrl);
                    if (is_array($parts) && !empty($parts['scheme']) && !empty($parts['host'])) {
                        $port = !empty($parts['port']) ? ':' . $parts['port'] : '';
                        $location = $parts['scheme'] . '://' . $parts['host'] . $port . $location;
                    }
                }
                $currentUrl = $location;
                continue;
            }
            if (!$execOk || $overflow || $status < 200 || $status >= 300 || $written <= 0) {
                @unlink($tmpFile);
                return false;
            }
            if (!@rename($tmpFile, $destination)) {
                @unlink($tmpFile);
                return false;
            }
            return true;
        }

        @unlink($tmpFile);
        return false;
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

        $filename = $safeName.$artistSuffix.$ext;
        $filepath = dirname(dirname(__FILE__)).'/temp/'.$source.'/'.$filename;
        $downpath = 'temp/'.$source.'/'.rawurlencode($filename);
        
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
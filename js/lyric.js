/**************************************************
 * MKOnlinePlayer v2.31
 * 歌词解析及滚动模块
 * 编写：mengkun(http://mkblog.cn)
 * 时间：2017-9-13
 *************************************************/

var lyricArea = $("#lyric");    // 歌词显示容器

// 在歌词区显示提示语（如歌词加载中、无歌词等）
function lyricTip(str) {
    lyricArea.empty().append($("<li class='lyric-tip'></li>").text(str));
}

// 歌曲加载完后的回调函数
// 参数：歌词源文件
function lyricCallback(str, id, lyricId, reqToken) {
    // 歌词区始终以“正在播放”队列为准（musicList[1]）。
    if (rem.playid === undefined || !musicList[1] || !musicList[1].item || !musicList[1].item[rem.playid]) {
        return;
    }

    // 若带了请求令牌，则仅允许“最新一次歌词请求”更新 UI
    if (reqToken && rem.lyricReqToken && String(reqToken) !== String(rem.lyricReqToken)) {
        return;
    }

    // 返回的歌词不是当前这首歌的，跳过
    var cur = musicList[1].item[rem.playid];
    var curSongId = (cur && cur.id !== undefined && cur.id !== null) ? String(cur.id) : '';
    var cbSongId = (id !== undefined && id !== null) ? String(id) : '';
    var curLyricId = (cur && cur.lyric_id !== undefined && cur.lyric_id !== null) ? String(cur.lyric_id) : '';
    var cbLyricId = (lyricId !== undefined && lyricId !== null) ? String(lyricId) : '';

    var matchBySongId = cbSongId && curSongId && cbSongId.toLowerCase() === curSongId.toLowerCase();
    var matchByLyricId = cbLyricId && curLyricId && cbLyricId.toLowerCase() === curLyricId.toLowerCase();
    if (!reqToken && !matchBySongId && !matchByLyricId) return;

    var parsed;
    try {
        parsed = parseLyric(str);
    } catch (e) {
        rem.lyric = '';
        rem.lyricPlain = false;
        lyricTip('歌词解析失败');
        return false;
    }

    if (!parsed || !parsed.lines || parsed.lines.length === 0) {
        rem.lyric = '';
        rem.lyricPlain = false;
        lyricTip('没有歌词');
        return false;
    }

    rem.lyric = parsed.lines;
    rem.lyricPlain = !parsed.synced;
    lyricArea.empty();
    lyricArea.scrollTop(0);
    rem.lastLyric = -1;

    // 全部以 .text() 安全渲染，彻底消除 DOM XSS，同时支持纯文本歌词静态展示
    if (rem.lyricPlain) {
        lyricArea.append($("<li class='lrc-item' style='opacity:0.6;font-size:12px;'></li>").text('— 纯文本歌词（不支持自动滚动）—'));
    }
    for (var i = 0; i < rem.lyric.length; i++) {
        var txt = rem.lyric[i].text;
        var li = $("<li></li>").attr('data-no', i).addClass('lrc-item');
        if (txt) {
            li.text(txt);
        } else {
            li.html('&nbsp;');
        }
        lyricArea.append(li);
    }
}

// 强制刷新当前时间点的歌词
// 参数：当前播放时间（单位：秒）
function refreshLyric(time) {
    if (!$.isArray(rem.lyric) || rem.lyric.length === 0 || rem.lyricPlain) return false;
    scrollLyric(time);
}

// 滚动歌词到指定句
// 参数：当前播放时间（单位：秒，支持小数精度）
function scrollLyric(time) {
    if (!$.isArray(rem.lyric) || rem.lyric.length === 0 || rem.lyricPlain) return false;
    if (typeof time !== 'number' || isNaN(time)) return false;

    var activeIdx = -1;
    for (var i = 0; i < rem.lyric.length; i++) {
        if (rem.lyric[i].time <= time + 0.15) {
            activeIdx = i;
        } else {
            break;
        }
    }
    if (activeIdx < 0) return false;
    if (rem.lastLyric === activeIdx) return true;

    rem.lastLyric = activeIdx;
    $(".lplaying").removeClass("lplaying");
    var activeTime = rem.lyric[activeIdx].time;
    var $active = $(".lrc-item[data-no='" + activeIdx + "']").addClass("lplaying");
    // 同时间戳双语行一并高亮
    for (var j = activeIdx - 1; j >= 0 && Math.abs(rem.lyric[j].time - activeTime) < 0.001; j--) {
        $(".lrc-item[data-no='" + j + "']").addClass("lplaying");
    }

    var scroll = 0;
    if ($active.length && $active[0]) {
        scroll = $active[0].offsetTop - (lyricArea.height() / 2) + ($active.outerHeight() / 2);
    }
    if (scroll < 0) scroll = 0;
    lyricArea.stop().animate({ scrollTop: scroll }, 600);
}

// 解析歌词（支持 [mm:ss] / [mm:ss.xx] / [mm:ss.xxx]、多时间戳、同时间戳双语合并、UTF-8 BOM 及无时间戳纯文本兜底）
function parseLyric(lrc) {
    if (!lrc || typeof lrc !== 'string') return { lines: [], synced: false };
    var cleaned = lrc.replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').replace(/\r/g, '\n');
    var rawLines = cleaned.split('\n');
    var tagReg = /^\[(ti|ar|al|by|offset|re|ve|id|hash|sign|qq|total):[^\]]*\]$/i;
    var timeReg = /\[(\d{1,3}):(\d{1,2})(?:[.:](\d+))?\]/g;

    var timed = [];
    var plain = [];
    for (var i = 0; i < rawLines.length; i++) {
        var line = rawLines[i].replace(/^\uFEFF/, '');
        if (!line.trim()) continue;
        if (tagReg.test(line.trim())) continue;

        timeReg.lastIndex = 0;
        var match;
        var stamps = [];
        while ((match = timeReg.exec(line)) !== null) {
            var min = parseInt(match[1], 10);
            var sec = parseInt(match[2], 10);
            var fracStr = match[3] || '';
            var frac = 0;
            if (fracStr.length === 1) frac = parseInt(fracStr, 10) / 10;
            else if (fracStr.length === 2) frac = parseInt(fracStr, 10) / 100;
            else if (fracStr.length >= 3) frac = parseInt(fracStr.slice(0, 3), 10) / 1000;
            stamps.push(min * 60 + sec + frac);
        }

        if (stamps.length > 0) {
            var text = line.replace(timeReg, '').trim();
            if (!text) continue;
            for (var k = 0; k < stamps.length; k++) {
                timed.push({ time: stamps[k], text: text, order: timed.length });
            }
        } else {
            var plainText = line.replace(/\[(?:ti|ar|al|by|offset|re|ve):[^\]]*\]/gi, '').trim();
            if (plainText) plain.push({ time: -1, text: plainText });
        }
    }

    if (timed.length > 0) {
        timed.sort(function(a, b) {
            if (Math.abs(a.time - b.time) > 0.0005) return a.time - b.time;
            return a.order - b.order;
        });
        return { lines: timed, synced: true };
    }
    return { lines: plain, synced: false };
}

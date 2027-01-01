/**************************************************
 * MKOnlinePlayer v2.4
 * Ajax 后台数据交互请求模块
 * 编写：mengkun(https://mkblog.cn)
 * 时间：2018-3-11
 *************************************************/

// 音源中文展示名（用于聚合搜索/推荐/搜同款标签）
function mkSourceLabel(src) {
    var map = {
        all: '聚合',
        netease: '网易云',
        tencent: 'QQ',
        joox: 'JOOX',
        bilibili: 'B站',
        kugou: '酷狗',
        kuwo: '酷我',
        audius: 'Audius',
        gd_netease: '网易云·GD'
    };
    return map[src] || src || '';
}

function mkNormalizeMatchText(str) {
    return String(str || '').toLowerCase().replace(/[\s\-_()（）【】\[\]《》'",，.。!！?？·~～|｜\/\\]+/g, '');
}

// 候选歌曲原版优先打分（开启 filterJunk 时强过滤 DJ / Live / 变速 / 伴奏，翻唱仅轻扣 -10）
function scoreSongCandidate(song, targetName, targetArtist, filterJunk) {
    var name = String(song && song.name || '');
    var album = String(song && song.album || '');
    var artist = $.isArray(song && song.artist) ? song.artist.join('/') : String(song && song.artist || '');
    var haystack = (name + ' ' + album + ' ' + artist).toLowerCase();
    var queryLower = (String(targetName || '') + ' ' + String(targetArtist || '')).toLowerCase();
    var useJunkFilter = (filterJunk !== undefined) ? !!filterJunk : (mkPlayer.filterJunk !== false);

    var score = 0;
    if (useJunkFilter) {
        var heavyGroups = [
            ['dj', '慢摇', '串烧', '电音版', '蹦迪', 'remix', 'mashup', '土嗨', '广场舞', '舞曲'],
            ['live', '现场', '演唱会', '音乐节', '巡演', 'liveshow', '打歌'],
            ['变速', '加速', '降速', '减速', '升调', '降调', '0.8x', '0.85x', '0.9x', '1.1x', '1.2x', '1.25x', '1.5x', 'speed up', 'sped up', 'slowed', 'nightcore'],
            ['伴奏', 'ktv', '消音', '纯伴奏', 'instrumental', '3d环绕', '8d', '环绕版', '搞笑版', '鬼畜', '恶搞', '铃声', '片段', '试听版', '高潮版']
        ];
        function hasKw(text, kw) {
            if (kw === 'dj' || kw === 'live' || kw === 'ktv' || kw === '8d') {
                return new RegExp('(?:^|[^a-z0-9])' + kw + '(?:$|[^a-z0-9])', 'i').test(text);
            }
            return text.indexOf(kw) !== -1;
        }
        for (var g = 0; g < heavyGroups.length; g++) {
            var grp = heavyGroups[g];
            var queryHas = false;
            for (var k = 0; k < grp.length; k++) {
                if (hasKw(queryLower, grp[k])) { queryHas = true; break; }
            }
            if (queryHas) continue;
            var hit = false;
            for (var m = 0; m < grp.length; m++) {
                if (hasKw(haystack, grp[m])) { hit = true; break; }
            }
            if (hit) {
                score -= 100;
                break;
            }
        }

        var mildKeywords = ['翻唱', 'cover'];
        for (var j = 0; j < mildKeywords.length; j++) {
            var mkw = mildKeywords[j];
            if (queryLower.indexOf(mkw) !== -1) continue;
            if (haystack.indexOf(mkw) !== -1) {
                score -= 10;
                break;
            }
        }
    }

    var normTarget = mkNormalizeMatchText(targetName);
    var normName = mkNormalizeMatchText(name);
    if (normTarget && normName) {
        if (normName === normTarget) score += 50;
        else if (normName.indexOf(normTarget) !== -1) score += 25;
    }

    var normTargetArtist = mkNormalizeMatchText(targetArtist);
    var normArtist = mkNormalizeMatchText(artist);
    if (normTargetArtist && normArtist) {
        if (normArtist === normTargetArtist || normArtist.indexOf(normTargetArtist) !== -1 || normTargetArtist.indexOf(normArtist) !== -1) {
            score += 30;
        }
    }

    if (album.trim() && album.toLowerCase().indexOf('抖音') === -1) {
        score += 10;
    }
    return score;
}

function pickBestRecommendSong(list, targetName, targetArtist) {
    if (!$.isArray(list) || !list.length) return null;
    var bestSong = null;
    var bestScore = -999999;
    for (var i = 0; i < list.length; i++) {
        var s = list[i];
        if (!s || !s.id) continue;
        var sc = scoreSongCandidate(s, targetName, targetArtist);
        if (sc > bestScore) {
            bestScore = sc;
            bestSong = s;
        }
    }
    return bestSong ? { song: bestSong, score: bestScore } : null;
}

// 从服务端拉取可用搜索音源列表（api.php?types=sources）
function ajaxLoadSources(callback) {
    $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: "types=sources",
        dataType: mkPlayer.dataType,
        success: function(jsonData) {
            if (jsonData && jsonData.success && $.isArray(jsonData.sources) && jsonData.sources.length > 0) {
                rem.sources = jsonData.sources;
                if (typeof callback === 'function') callback(rem.sources);
            }
        },
        error: function() {
            // 拉取失败时保留前端默认/已缓存音源选项
        }
    });
}

// ajax加载搜索结果
function ajaxSearch() {
    if(rem.wd === ""){
        layer.msg('搜索内容不能为空', {anim:6});
        return false;
    }

    if(rem.loadPage == 1) { // 弹出搜索提示
        var tmpLoading = layer.msg('搜索中', {icon: 16,shade: [0.75,'#000']});
    }

    $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: "types=search&count=" + mkPlayer.loadcount + "&source=" + encodeURIComponent(rem.source) + "&pages=" + rem.loadPage + "&name=" + encodeURIComponent(rem.wd) + "&filter_vip=" + mkPlayer.filterVip + "&filter_junk=" + (mkPlayer.filterJunk !== false),
        dataType: mkPlayer.dataType,
        complete: function(XMLHttpRequest, textStatus) {
            if(tmpLoading) layer.close(tmpLoading);    // 关闭加载中动画
        },  // complete
        success: function(jsonData){

            // 调试信息输出
            if(mkPlayer.debug) {
                console.debug("搜索结果数：" + jsonData.length);
            }

            if(rem.loadPage == 1)   // 加载第一页，清空列表
            {
                if(jsonData.length === 0)   // 返回结果为零
                {
                    layer.msg('没有找到相关歌曲', {anim:6});
                    return false;
                }
                musicList[0].item = [];
                rem.mainList.html('');   // 清空列表中原有的元素
                addListhead();      // 加载列表头
            } else {
                $("#list-foot").remove();     //已经是加载后面的页码了，删除之前的“加载更多”提示
            }

            if(jsonData.length === 0)
            {
                addListbar("nomore");  // 加载完了
                return false;
            }

            var tempItem = [], no = musicList[0].item.length;

            for (var i = 0; i < jsonData.length; i++) {
                no ++;
                tempItem =  {
                    id: jsonData[i].id,  // 音乐ID
                    name: jsonData[i].name,  // 音乐名字
                    artist: $.isArray(jsonData[i].artist) ? jsonData[i].artist.join('/') : (jsonData[i].artist || ''), // 艺术家名字
                    album: jsonData[i].album,    // 专辑名字
                    source: jsonData[i].source,     // 音乐来源
                    url_id: jsonData[i].url_id,  // 链接ID
                    pic_id: jsonData[i].pic_id,  // 封面ID
                    lyric_id: jsonData[i].lyric_id,  // 歌词ID
                    pic: jsonData[i].pic || null,    // 专辑图片
                    url: null   // mp3链接
                };
                musicList[0].item.push(tempItem);   // 保存到搜索结果临时列表中
                addItem(no, tempItem.name, tempItem.artist, tempItem.album, tempItem.source);  // 在前端显示
            }

            rem.dislist = 0;    // 当前显示的是搜索列表
            rem.loadPage ++;    // 已加载的列数+1

            dataBox("list");    // 在主界面显示出播放列表
            refreshList();  // 刷新列表，添加正在播放样式

            if(rem.source === 'all' || no < mkPlayer.loadcount) {
                addListbar("nomore");  // 聚合搜索或未满页均不再分页
            } else {
                addListbar("more");     // 还可以点击加载更多
            }

            if(rem.loadPage == 2) listToTop();    // 播放列表滚动到顶部
        },   //success
        error: function(XMLHttpRequest, textStatus, errorThrown) {
            layer.msg('搜索结果获取失败 - ' + XMLHttpRequest.status);
            console.error(XMLHttpRequest + textStatus + errorThrown);
        }   // error
    });//ajax
}

// 完善获取音乐信息
// 音乐所在列表ID、音乐对应ID、回调函数
function ajaxUrl(music, callback)
{
    // 已经有数据，直接回调
    if(music.url !== null && music.url !== "err" && music.url !== "") {
        callback(music);
        return true;
    }
    // id为空，赋值链接错误。直接回调
    if(music.id === null) {
        music.url = "err";
        updateMinfo(music); // 更新音乐信息
        callback(music);
        return true;
    }

    var reqUrlId = (music.url_id && music.url_id !== 'null') ? music.url_id : music.id;
    $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: "types=url&id=" + encodeURIComponent(reqUrlId) + "&source=" + encodeURIComponent(music.source),
        dataType: mkPlayer.dataType,
        success: function(jsonData){
            var url = (jsonData && typeof jsonData.url === "string") ? jsonData.url : "";
            // 调试信息输出
            if(mkPlayer.debug) {
                console.debug("歌曲链接：" + url);
            }

            // 解决网易云音乐部分歌曲无法播放问题
            if(music.source == "netease") {
                if(url === "") {
                    url = "https://music.163.com/song/media/outer/url?id=" + encodeURIComponent(reqUrlId) + ".mp3";
                } else {
                    url = url.replace(/m7c\.music\./g, "m7.music.");
                    url = url.replace(/m8c\.music\./g, "m8.music.");
                }
            }

            if(url === "") {
                music.url = "err";
            } else {
                music.url = url;    // 记录结果
            }

            updateMinfo(music); // 更新音乐信息

            callback(music);    // 回调函数
            return true;
        },   //success
        error: function(XMLHttpRequest, textStatus, errorThrown) {
            layer.msg('歌曲链接获取失败 - ' + textStatus);
            console.error('ajaxUrl 获取链接失败:', XMLHttpRequest, textStatus, errorThrown);

            // 标记为错误并回调，让播放器能继续处理（比如跳过当前歌曲尝试下一首）
            music.url = "err";
            updateMinfo(music);
            callback(music);
        }   // error
    }); //ajax

}

// 用临时 <audio> 真实探测播放地址是否可播（与实际播放完全同链路）：
// API 只校验“能解析出链接”，但 VIP/下架/链接过期 时 CDN 仍可能 403/404，
// 只有媒体元素真实去请求才会暴露（loadedmetadata=可播 / error 或超时=不可播）。
// cb(ok: Boolean)
function probeMediaPlayable(url, cb) {
    var finished = false;
    var media = null;
    var timer = setTimeout(function() { finish(false); }, 8000);

    function finish(ok) {
        if (finished) return;
        finished = true;
        clearTimeout(timer);
        if (media) {
            media.removeAttribute('src');   // 中断加载
            media.load();
            media = null;
        }
        cb(ok);
    }

    try {
        media = new Audio();
        media.preload = 'auto';
        media.addEventListener('loadedmetadata', function() { finish(true); });
        media.addEventListener('error', function() { finish(false); });
        media.src = url;
    } catch (e) {
        finish(false);
    }
}

// 检测一首歌“此刻到底能不能播”（供“检测收藏”使用）
// 与 ajaxUrl 保持同一判定口径（含网易云兜底），但有四点不同：
//   1) 强制重新请求 types=url，不吃 music.url 缓存，避免“假有效”
//   2) 解析出链接后再用 <audio> 真实探活（probeMediaPlayable），
//      避免“能解析但 CDN 403/404 / 下架”的误判
//   3) 带重试：网络层失败、空链接、探活失败 都会重试，规避临时抖动误判
//   4) 不调用 updateMinfo，避免污染播放器里现有的 music 数据
// callback(result)：result = { ok: Boolean, url: String|null }
function checkMusicUrl(music, callback, opts) {
    opts = opts || {};
    var maxAttempts = opts.maxAttempts || 3;            // 含首次，最多尝试 3 次
    var retryDelays = opts.retryDelays || [500, 1000];  // 各次重试前的退避(ms)

    // id 为空，直接判失效，无需请求
    if (music.id === null || music.id === undefined || music.id === "") {
        callback({ ok: false, url: null });
        return;
    }

    var attempt = 0;

    function retryOrFail() {
        if (attempt < maxAttempts) {
            var delay = retryDelays[attempt - 1];
            if (delay === undefined) delay = retryDelays[retryDelays.length - 1] || 800;
            setTimeout(tryOnce, delay);
        } else {
            callback({ ok: false, url: null });
        }
    }

    function tryOnce() {
        attempt++;
        var reqCheckId = (music.url_id && music.url_id !== 'null') ? music.url_id : music.id;
        $.ajax({
            type: mkPlayer.method,
            url: mkPlayer.api,
            data: "types=url&id=" + encodeURIComponent(reqCheckId) + "&source=" + encodeURIComponent(music.source),
            dataType: mkPlayer.dataType,
            success: function(jsonData) {
                var url = (jsonData && typeof jsonData.url === "string") ? jsonData.url : "";

                // 与 ajaxUrl 一致：网易云拿不到链接时回退 outer 链接并修正 m7c/m8c 域名
                if (music.source == "netease") {
                    if (url === "") {
                        url = "https://music.163.com/song/media/outer/url?id=" + encodeURIComponent(reqCheckId) + ".mp3";
                    } else {
                        url = url.replace(/m7c\.music\./g, "m7.music.").replace(/m8c\.music\./g, "m8.music.");
                    }
                }

                if (url === "") {
                    retryOrFail();   // 拿到空链接：可能是源临时抖动，重试
                    return;
                }

                // 关键：链接“解析出”不等于“能播”——对真实地址做媒体级探测（与实际播放同链路）。
                // 下架曲（outer url 302 到 404）、VIP 防盗链 403、链接过期 都会被真实拦出来。
                probeMediaPlayable(url, function(playable) {
                    if (playable) {
                        callback({ ok: true, url: url });
                    } else {
                        retryOrFail();   // 探活失败视为本次失败，重试
                    }
                });
            },
            error: function() {
                retryOrFail();       // 网络层失败：可能是临时抖动，重试
            }
        });
    }

    tryOnce();
}

// 完善获取音乐封面图
// 包含音乐信息的数组、回调函数
function ajaxPic(music, callback)
{
    // 已经有数据，直接回调
    if(music.pic !== null && music.pic !== "err" && music.pic !== "") {
        callback(music);
        return true;
    }
    // pic_id 为空，赋值链接错误。直接回调
    if(!music.pic_id || music.pic_id === "null" || music.pic_id === "undefined") {
        music.pic = "err";
        updateMinfo(music); // 更新音乐信息
        callback(music);
        return true;
    }

    $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: "types=pic&id=" + encodeURIComponent(music.pic_id) + "&source=" + encodeURIComponent(music.source),
        dataType: mkPlayer.dataType,
        success: function(jsonData){
            var picUrl = (jsonData && typeof jsonData.url === "string") ? jsonData.url : "";
            if(mkPlayer.debug) {
                console.log("歌曲封面：" + picUrl);
            }

            if(picUrl !== "") {
                music.pic = picUrl;    // 记录结果
            } else {
                music.pic = "err";
            }

            updateMinfo(music); // 更新音乐信息

            callback(music);    // 回调函数
            return true;
        },   //success
        error: function(XMLHttpRequest, textStatus, errorThrown) {
            layer.msg('歌曲封面获取失败 - ' + XMLHttpRequest.status);
            console.error(XMLHttpRequest + textStatus + errorThrown);
        }   // error
    }); //ajax

}

// ajax加载用户歌单
// 参数：歌单网易云 id, 歌单存储 id，回调函数
function ajaxPlayList(lid, id, callback) {
    if(!lid) return false;

    // 已经在加载了，跳过
    if(musicList[id].isloading === true) {
        return true;
    }

    musicList[id].isloading = true; // 更新状态：列表加载中

    $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: "types=playlist&id=" + lid,
        dataType: mkPlayer.dataType,
        complete: function(XMLHttpRequest, textStatus) {
            musicList[id].isloading = false;    // 列表已经加载完了
        },  // complete
        success: function(jsonData){
            // 检查数据有效性
            if (!jsonData || !jsonData.playlist) {
                if (mkPlayer.debug) console.error("歌单数据缺失或格式错误", jsonData);
                layer.msg('无法获取歌单信息');
                return;
            }

            var creator = jsonData.playlist.creator || {};
            var tempList = {
                id: lid,    // 列表的网易云 id
                name: jsonData.playlist.name || '',   // 列表名字
                cover: jsonData.playlist.coverImgUrl || '',   // 列表封面
                creatorName: creator.nickname || '',   // 列表创建者名字
                creatorAvatar: creator.avatarUrl || '',   // 列表创建者头像
                item: []
            };

            if(tempList.cover !== '') {
                tempList.cover = tempList.cover + (tempList.cover.indexOf('?') === -1 ? '?param=200y200' : '&param=200y200');
            } else {
                tempList.cover = musicList[id].cover;
            }

            if($.isArray(jsonData.playlist.tracks) && jsonData.playlist.tracks.length > 0) {
                for (var i = 0; i < jsonData.playlist.tracks.length; i++) {
                    var tr = jsonData.playlist.tracks[i] || {};
                    var arArr = $.isArray(tr.ar) ? tr.ar : [];
                    var artistStr = arArr.map(function(a) { return (a && a.name) ? a.name : ''; }).filter(Boolean).join('/');
                    var alObj = tr.al || {};
                    var trPic = alObj.picUrl ? (alObj.picUrl + (alObj.picUrl.indexOf('?') === -1 ? '?param=300y300' : '&param=300y300')) : '';
                    tempList.item.push({
                        id: tr.id,
                        name: tr.name || '',
                        artist: artistStr,
                        album: alObj.name || '',
                        source: "netease",
                        url_id: tr.id,
                        pic_id: '',
                        lyric_id: tr.id,
                        pic: trPic,
                        url: null
                    });
                }
            }

            // 歌单用户 id 不能丢
            if(musicList[id].creatorID) {
                tempList.creatorID = musicList[id].creatorID;
                if(musicList[id].creatorID === rem.uid) {   // 是当前登录用户的歌单，要保存到缓存中
                    var tmpUlist = playerReaddata('ulist');    // 读取本地记录的用户歌单
                    if(tmpUlist) {  // 读取到了
                        for(i=0; i<tmpUlist.length; i++) {  // 匹配歌单
                            if(tmpUlist[i].id == lid) {
                                tmpUlist[i] = tempList; // 保存歌单中的歌曲
                                playerSavedata('ulist', tmpUlist);  // 保存
                                break;
                            }
                        }
                    }
                }
            }

            // 存储列表信息
            musicList[id] = tempList;

            // 首页显示默认列表
            if(id == mkPlayer.defaultlist) loadList(id);
            if(callback) callback(id);    // 调用回调函数

            // 改变前端列表
            $(".sheet-item[data-no='" + id + "'] .sheet-cover").attr('src', tempList.cover);    // 专辑封面
            $(".sheet-item[data-no='" + id + "'] .sheet-name").text(tempList.name);     // 专辑名字（防 XSS）

            // 调试信息输出
            if(mkPlayer.debug) {
                console.debug("歌单 [" +tempList.name+ "] 中的音乐获取成功");
            }
        },   //success
        error: function(XMLHttpRequest, textStatus, errorThrown) {
            layer.msg('歌单读取失败 - ' + XMLHttpRequest.status);
            console.error(XMLHttpRequest + textStatus + errorThrown);
            $(".sheet-item[data-no='" + id + "'] .sheet-name").html('<span style="color: #EA8383">读取失败</span>');     // 专辑名字
        }   // error
    });//ajax
}

// ajax加载歌词
// 参数：音乐对象，回调函数
// 增加一次自动重试机制：请求失败后延时重试 1 次
function ajaxLyric(music, callback, retry, force, reqToken) {
    // 若存在上一次未完成的歌词请求或延迟重试定时器，先中止，避免旧歌回调覆盖新歌
    try {
        if (rem.lyricRetryTimer) {
            clearTimeout(rem.lyricRetryTimer);
            rem.lyricRetryTimer = null;
        }
        if (rem.lyricAjax && rem.lyricAjax.readyState !== 4) {
            rem.lyricAjax.abort();
        }
    } catch (e) {}

    // 生成并记录本次歌词请求令牌（含无歌词早退路径，防止旧歌回包晚到覆盖）
    if (!reqToken) {
        reqToken = String(Date.now()) + '_' + String(music.source || '') + '_' + String(music.lyric_id || '') + '_' + String(music.id || '');
    }
    rem.lyricReqToken = reqToken;

    lyricTip(force ? '歌词重新加载中...' : '歌词加载中...');

    // 允许没有 lyric_id 但有歌名的曲目继续请求服务端走网易云/LRCLIB 兜底
    var effectiveLyricId = (music.lyric_id && music.lyric_id !== 'null') ? music.lyric_id : (music.id || '');
    if(!effectiveLyricId && !music.name) {
        rem.lyric = '';
        rem.lyricPlain = false;
        lyricTip('没有歌词');
        return;
    }

    var dataStr = "types=lyric&id=" + encodeURIComponent(effectiveLyricId)
        + "&source=" + encodeURIComponent(music.source || '')
        + "&name=" + encodeURIComponent(music.name || '')
        + "&artist=" + encodeURIComponent($.isArray(music.artist) ? music.artist.join('/') : (music.artist || ''));
    if (force) {
        dataStr += "&_t=" + Date.now();
    }

    rem.lyricAjax = $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: dataStr,
        dataType: mkPlayer.dataType,
        cache: false,
        // 避免接口长时间无响应导致一直卡在“歌词加载中..."
        timeout: 20000,
        success: function(jsonData){
            if (String(reqToken) !== String(rem.lyricReqToken)) {
                return;
            }
            // 调试信息输出
            if (mkPlayer.debug) {
                console.debug("歌词获取成功");
            }

            if (jsonData && jsonData.lyric) {
                // 传入歌曲ID + 歌词ID：用于回调侧做更稳健的幂等性校验（兼容不同来源的类型差异）
                callback(jsonData.lyric, music.id, music.lyric_id, reqToken);
            } else {
                // 成功但无歌词：明确提示“没有歌词”，并清理状态
                rem.lyric = '';
                rem.lyricPlain = false;
                lyricTip('没有歌词');
            }
        },   //success
        error: function(XMLHttpRequest, textStatus, errorThrown) {
            // 主动 abort 或已切歌的过期请求不提示失败、也不覆盖新歌状态
            if (textStatus === 'abort' || String(reqToken) !== String(rem.lyricReqToken)) {
                return;
            }
            layer.msg('歌词读取失败 - ' + XMLHttpRequest.status);
            console.error(XMLHttpRequest + textStatus + errorThrown);
            // 失败时自动重试一次（仅重试 1 次），回调触发前再次核验 reqToken
            if (!retry) {
                rem.lyricRetryTimer = setTimeout(function(){
                    rem.lyricRetryTimer = null;
                    if (String(reqToken) !== String(rem.lyricReqToken)) {
                        return;
                    }
                    ajaxLyric(music, callback, true, force, reqToken);
                }, 800);
            } else {
                // 二次失败：明确提示请求失败，并清理状态
                rem.lyric = '';
                rem.lyricPlain = false;
                lyricTip('歌词读取失败');
            }
        }   // error
    });//ajax
}


// ajax加载用户的播放列表
// 参数 用户的网易云 id
function ajaxUserList(uid)
{
    var tmpLoading = layer.msg('加载中...', {icon: 16,shade: [0.75,'#000']});
    $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: "types=userlist&uid=" + uid,
        dataType: mkPlayer.dataType,
        complete: function(XMLHttpRequest, textStatus) {
            if(tmpLoading) layer.close(tmpLoading);    // 关闭加载中动画
        },  // complete
        success: function(jsonData){
            if(!jsonData || jsonData.code == "-1" || jsonData.code == 400){
                layer.msg('用户 uid 输入有误', {anim:6});
                return false;
            }

            if(!$.isArray(jsonData.playlist) || jsonData.playlist.length === 0)
            {
                layer.msg('没找到用户 ' + uid + ' 的歌单', {anim:6});
                return false;
            }else{
                var tempList,userList = [];
                $("#sheet-bar").remove();   // 移除登陆条
                rem.uid = uid;  // 记录已同步用户 uid
                var firstCreator = jsonData.playlist[0] && jsonData.playlist[0].creator;
                rem.uname = (firstCreator && firstCreator.nickname) ? firstCreator.nickname : ('用户' + uid);
                layer.msg('欢迎您 ' + mkEscapeHtml(rem.uname));
                // 记录登录用户
                playerSavedata('uid', rem.uid);
                playerSavedata('uname', rem.uname);

                for (var i = 0; i < jsonData.playlist.length; i++)
                {
                    var plCreator = jsonData.playlist[i] && jsonData.playlist[i].creator;
                    // 获取歌单信息
                    tempList = {
                        id: jsonData.playlist[i].id,    // 列表的网易云 id
                        name: jsonData.playlist[i].name,   // 列表名字
                        cover: jsonData.playlist[i].coverImgUrl  + "?param=200y200",   // 列表封面
                        creatorID: uid,   // 列表创建者id
                        creatorName: (plCreator && plCreator.nickname) ? plCreator.nickname : rem.uname,   // 列表创建者名字
                        creatorAvatar: (plCreator && plCreator.avatarUrl) ? plCreator.avatarUrl : '',   // 列表创建者头像
                        item: []
                    };
                    // 存储并显示播放列表
                    addSheet(musicList.push(tempList) - 1, tempList.name, tempList.cover);
                    userList.push(tempList);
                }
                playerSavedata('ulist', userList);
                // 显示退出登录的提示条
                sheetBar();
            }
            // 调试信息输出
            if(mkPlayer.debug) {
                console.debug("用户歌单获取成功 [用户网易云ID：" + uid + "]");
            }
        },   //success
        error: function(XMLHttpRequest, textStatus, errorThrown) {
            layer.msg('歌单同步失败 - ' + XMLHttpRequest.status);
            console.error(XMLHttpRequest + textStatus + errorThrown);
        }   // error
    });//ajax
    return true;
}

// 智能推荐相关功能
// 加载推荐歌单
function loadRecommendList(listIndex) {
    // 优先使用用户配置的域名，否则回落为当前页面的域名（自动带 http/https）
    var domain = mkPlayer.recommendDomain && mkPlayer.recommendDomain.trim()
        ? mkPlayer.recommendDomain.trim()
        : (location.protocol + '//' + location.host);
    if (domain.slice(-1) === '/') domain = domain.slice(0, -1);

    // Token 是必填项
    var token = mkPlayer.recommendToken ? mkPlayer.recommendToken.trim() : "";
    if (!token) {
        layer.msg('请先在设置中配置推荐服务 Token', {icon: 5, time: 3000});
        return;
    }

    var loadingMsg = layer.msg('正在生成个性化推荐...', {icon: 16, shade: [0.25, '#000'], time: 0});

    // 定义核心推荐请求函数
    var requestRecommendation = function(favList) {
        if (!favList || favList.length === 0) {
            favList = ["流行音乐"]; // 默认兜底
        }

        $.ajax({
            type: "POST",
            url: domain + "/api/v1/recommend/music?async=true",
            headers: {
                "Authorization": "Bearer " + token,
                "Content-Type": "application/json"
            },
            data: JSON.stringify({ favorites: favList }),
            dataType: "json",
            success: function(data) {
                if (data.task_id) {
                    pollRecommendTask(data.task_id, listIndex, loadingMsg, token);
                } else {
                    layer.close(loadingMsg);
                    layer.msg('推荐服务未返回任务ID', {icon: 5});
                }
            },
            error: function(xhr) {
                layer.close(loadingMsg);
                if (xhr.status === 401) {
                    layer.msg('鉴权失败(401)：请检查设置中的Token是否正确', {icon: 5, time: 3000});
                } else {
                    var errMsg = '推荐请求失败';
                    if (xhr.responseJSON && xhr.responseJSON.error) {
                        errMsg += ': ' + xhr.responseJSON.error;
                    } else {
                        errMsg += ': ' + xhr.status;
                    }
                    layer.msg(errMsg, {icon: 5});
                }
            }
        });
    };

    // 先尝试获取收藏列表
    $.ajax({
        type: mkPlayer.method,
        url: mkPlayer.api,
        data: "types=collections&action=list",
        dataType: mkPlayer.dataType,
        success: function(jsonData) {
            var favorites = [];
            if (jsonData.success && jsonData.collections) {
                // 根据设置决定“参考收藏数量”（默认沿用历史行为：20）
                var targetCount = parseInt(mkPlayer.recommendFavCount, 10);
                if (isNaN(targetCount) || targetCount <= 0) targetCount = 20;

                // 使用副本避免污染原始数据
                var collectionList = (jsonData.collections || []).slice();
                var total = collectionList.length;

                // Fisher-Yates Shuffle（全量打乱）
                for (var s = total - 1; s > 0; s--) {
                    var r = Math.floor(Math.random() * (s + 1));
                    var t = collectionList[s];
                    collectionList[s] = collectionList[r];
                    collectionList[r] = t;
                }

                if (total > 0) {
                    if (targetCount < total) {
                        // 小于收藏总数：随机抽取 targetCount 条
                        for (var i = 0; i < targetCount; i++) {
                            if (collectionList[i] && collectionList[i].name) {
                                favorites.push(collectionList[i].name);
                            }
                        }
                    } else {
                        // 大于等于收藏总数：收藏打乱后全部传递
                        for (var k = 0; k < total; k++) {
                            if (collectionList[k] && collectionList[k].name) {
                                favorites.push(collectionList[k].name);
                            }
                        }
                    }
                }
            }

            // 如果收藏为空，尝试使用播放历史
            if (favorites.length === 0) {
                 if (musicList[2].item && musicList[2].item.length > 0) {
                    for (var i = 0; i < Math.min(musicList[2].item.length, 10); i++) {
                         if(musicList[2].item[i].name) favorites.push(musicList[2].item[i].name);
                    }
                }
            }

            requestRecommendation(favorites);
        },
        error: function() {
            // 获取收藏失败，尝试使用播放历史
            var favorites = [];
             if (musicList[2].item && musicList[2].item.length > 0) {
                for (var i = 0; i < Math.min(musicList[2].item.length, 10); i++) {
                     if(musicList[2].item[i].name) favorites.push(musicList[2].item[i].name);
                }
            }
            requestRecommendation(favorites);
        }
    });
}

// 轮询推荐任务状态
function pollRecommendTask(taskId, listIndex, loadingMsg, token, attempt) {
    attempt = attempt || 0;
    if (attempt >= 120) {
        layer.close(loadingMsg);
        layer.msg('推荐任务超时，请重试', {icon: 5});
        return;
    }
    var delay = attempt < 10 ? 300 : 1000;
    // 与请求保持同一域名逻辑（再次从 mkPlayer 或 location 计算，避免为空）
    var domain = mkPlayer.recommendDomain && mkPlayer.recommendDomain.trim()
        ? mkPlayer.recommendDomain.trim()
        : (location.protocol + '//' + location.host);
    if (domain.slice(-1) === '/') domain = domain.slice(0, -1);
    setTimeout(function() {
        $.ajax({
            type: "GET",
            url: domain + "/api/v1/recommend/result/" + taskId,
            headers: {
                "Authorization": "Bearer " + token
            },
            success: function(data) {
                console.log("轮询任务状态:", data);
                if (data.status === "processing" || data.status === "pending") {
                    pollRecommendTask(taskId, listIndex, loadingMsg, token, attempt + 1);
                } else if (data.status === "completed") {
                    processRecommendItems(data.data.items, listIndex, loadingMsg);
                } else if (data.status === "failed") {
                    layer.close(loadingMsg);
                    console.error("任务处理失败:", data.error);
                    layer.msg('推荐任务失败: ' + (data.error || '未知错误'));
                } else {
                    layer.close(loadingMsg);
                    console.warn("未知任务状态:", data.status);
                    layer.msg('未知任务状态: ' + data.status);
                }
            },
            error: function(xhr, textStatus, errorThrown) {
                layer.close(loadingMsg);
                console.error("轮询请求失败:", textStatus, errorThrown, xhr);
                if (textStatus === 'parsererror') {
                    layer.msg('轮询接口返回数据格式错误', {icon: 5});
                } else {
                    layer.msg('查询任务状态失败: ' + xhr.status);
                }
            }
        });
    }, delay);
}

// 处理推荐结果（支持自定义推荐搜索源 + 反 DJ/Live/变速择优 + 跨源兜底 + 轻量节流防 JOOX 429）
function processRecommendItems(items, listIndex, loadingMsg) {
    if (!items || items.length === 0) {
        layer.close(loadingMsg);
        layer.msg('没有推荐结果');
        return;
    }

    console.log("推荐服务返回的原始列表:", items);

    musicList[listIndex].item = []; // 清空原有列表
    var results = new Array(items.length);
    var totalItems = items.length;
    var rateLimitedSources = {};

    // 构建推荐搜索源优先级列表
    var prefSource = (mkPlayer.recommendSource && mkPlayer.recommendSource.trim()) ? mkPlayer.recommendSource.trim() : 'auto';
    var defaultChain = ['joox', 'netease', 'bilibili', 'kuwo'];
    var sourceChain;
    if (prefSource === 'auto' || prefSource === 'all') {
        sourceChain = defaultChain.slice();
    } else {
        sourceChain = [prefSource];
        for (var scIdx = 0; scIdx < defaultChain.length; scIdx++) {
            if (defaultChain[scIdx] !== prefSource) sourceChain.push(defaultChain[scIdx]);
        }
    }

    function finishAll() {
        var filtered = results.filter(function(item) { return item; });
        var seen = {};
        var deduped = [];
        for (var i = 0; i < filtered.length; i++) {
            var it = filtered[i];
            var key = (it.name || '').trim().toLowerCase();
            if (!key) {
                deduped.push(it);
                continue;
            }
            if (!seen[key]) {
                seen[key] = true;
                deduped.push(it);
            }
        }

        musicList[listIndex].item = deduped;
        musicList[listIndex]._recommendDirty = true;
        layer.close(loadingMsg);

        if (deduped.length === 0) {
            layer.msg('未能匹配到可播放的推荐歌曲');
            return;
        }

        rem.dislist = listIndex;
        loadList(listIndex);
        listClick(0);

        layer.msg('智能推荐已更新（共 ' + deduped.length + ' 首），已自动播放第一首');
    }

    // 顺序限流处理，避免一口气并发 15 首把 JOOX 刷出 429
    var cursor = 0;
    function processNext() {
        if (cursor >= totalItems) {
            finishAll();
            return;
        }
        var idx = cursor++;
        var item = items[idx] || {};
        var name = String(item.name || '').trim();
        var artist = String(item.artist || item.singer || '').trim();
        if (!name) {
            processNext();
            return;
        }
        searchBestSongAcrossSources(name, artist, sourceChain, rateLimitedSources, function(song) {
            results[idx] = song;
            setTimeout(processNext, 180);
        });
    }

    processNext();
}

function buildSongFromSearchItem(chosenData) {
    var song = {
        id: chosenData.id,
        name: chosenData.name,
        artist: $.isArray(chosenData.artist) ? chosenData.artist.join('/') : (chosenData.artist || ''),
        album: chosenData.album || '',
        source: chosenData.source,
        url_id: chosenData.url_id || chosenData.id,
        pic_id: chosenData.pic_id || '',
        lyric_id: chosenData.lyric_id || chosenData.id,
        pic: chosenData.pic || null,
        url: null
    };
    if (chosenData.fee !== undefined) song.fee = chosenData.fee;
    if (chosenData.pay !== undefined) song.pay = chosenData.pay;
    if (chosenData.privilege !== undefined) song.privilege = chosenData.privilege;
    return song;
}

// 按优先级跨源搜索单曲：过滤 DJ / Live / 变速 / 伴奏；某源只有劣质版或 429 时自动切下一源
function searchBestSongAcrossSources(name, artist, sourceChain, rateLimitedSources, callback) {
    var query = artist ? (name + ' ' + artist) : name;
    var srcIdx = 0;
    var backupPick = null; // 记录分最高的低质备选（万一全源都只有劣质版才兜底）

    function trySource() {
        while (srcIdx < sourceChain.length && rateLimitedSources[sourceChain[srcIdx]]) {
            srcIdx++;
        }
        if (srcIdx >= sourceChain.length) {
            callback(backupPick ? buildSongFromSearchItem(backupPick.song) : null);
            return;
        }
        var src = sourceChain[srcIdx++];
        $.ajax({
            type: mkPlayer.method,
            url: mkPlayer.api,
            data: "types=search&count=15&source=" + encodeURIComponent(src) + "&pages=1&name=" + encodeURIComponent(query) + "&filter_vip=" + mkPlayer.filterVip,
            dataType: mkPlayer.dataType,
            success: function(jsonData) {
                var picked = pickBestRecommendSong(jsonData, name, artist);
                if (picked) {
                    if (picked.score >= 0 || mkPlayer.filterJunk === false) {
                        callback(buildSongFromSearchItem(picked.song));
                        return;
                    }
                    if (!backupPick || picked.score > backupPick.score) {
                        backupPick = picked;
                    }
                }
                trySource();
            },
            error: function(xhr) {
                if (xhr && xhr.status === 429) {
                    rateLimitedSources[src] = true;
                }
                trySource();
            }
        });
    }

    trySource();
}

// 保留兼容旧调用名
function searchAndAddSong(keyword, source, callback) {
    searchBestSongAcrossSources(keyword, '', [source || 'netease'], {}, callback);
}

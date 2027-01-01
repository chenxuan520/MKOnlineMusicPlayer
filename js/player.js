/**************************************************
 * MKOnlinePlayer v2.41
 * 播放器主功能模块
 * 编写：mengkun(https://mkblog.cn)
 * 时间：2018-3-13
 *************************************************/
// 播放器功能配置
var mkPlayer = {
    api: "api.php", // api地址
    loadcount: 20,  // 搜索结果一次加载多少条
    comments: true, // 是否开启歌曲评论功能
    method: "POST",     // 数据传输方式(POST/GET)
    dataType: "json",   // 服务器返回的数据格式(json/jsonp)
    defaultlist: 4,    // 默认要显示的播放列表编号
    autoplay: false,    // 是否自动播放(true/false) *此选项在移动端可能无效
    coverbg: true,      // 是否开启封面背景(true/false) *开启后会有些卡
    mcoverbg: true,     // 是否开启[移动端]封面背景(true/false)
    dotshine: true,    // 是否开启播放进度条的小点闪动效果[不支持IE](true/false) *开启后会有些卡
    mdotshine: false,   // 是否开启[移动端]播放进度条的小点闪动效果[不支持IE](true/false)
    placard: true,   // 是否开启显示公告弹窗，公告内容在index.html最底部配置
    volume: 0.3,        // 默认音量值(0~1之间)
    version: "v2.44",    // 播放器当前版本号(仅供调试)
    debug: false,   // 是否开启调试模式(true/false)
    tempPath: "temp/", // 临时文件目录
    filterVip: true, // 默认开启 VIP 过滤
    filterJunk: true, // 默认开启 DJ / Live / 变速 / 伴奏 降权过滤
    skipVip: true, // 默认开启自动跳过 VIP 歌曲 (短歌曲)
    autoLoad: false, // 默认关闭自动加载列表
    loadAllSheets: false, // 默认关闭：仅加载前6张列表（除系统/推荐外）
    hotCommentsOnly: false, // 默认关闭只看热门评论
    recommendDomain: '', // 推荐服务域名
    recommendToken: '', // 推荐服务 Token
    recommendSource: 'auto', // 智能推荐默认搜索源：auto（多源择优）/ joox / netease / bilibili / kugou / kuwo / tencent
    recommendFavCount: 20, // 推荐时参考的收藏数量（默认沿用历史行为：20）
    checkRetry: 3, // “检测收藏”每首最多尝试次数（含首次，范围 1~5）
    bgConfig: { type: 'default', url: '' } // 背景设置配置
};

// 移除硬编码密码，改为服务端认证

// 页面加载完成后执行
$(function() {
    // 读取本地存储的 VIP 过滤设置
    var storedFilterVip = playerReaddata('filterVip');
    if (storedFilterVip !== null && storedFilterVip !== undefined) {
        mkPlayer.filterVip = storedFilterVip;
    }

    // 读取本地存储的 DJ / Live / 变速 过滤设置
    var storedFilterJunk = playerReaddata('filterJunk');
    if (storedFilterJunk !== null && storedFilterJunk !== undefined) {
        mkPlayer.filterJunk = storedFilterJunk;
    }
    
    // 读取本地存储的 自动跳过 VIP 歌曲设置
    var storedSkipVip = playerReaddata('skipVip');
    if (storedSkipVip !== null && storedSkipVip !== undefined) {
        mkPlayer.skipVip = storedSkipVip;
    }

    // 读取本地存储的 自动加载列表设置
    var storedAutoLoad = playerReaddata('autoLoad');
    if (storedAutoLoad !== null && storedAutoLoad !== undefined) {
        mkPlayer.autoLoad = storedAutoLoad;
    }

    // 读取本地存储的 加载全部列表设置
    var storedLoadAllSheets = playerReaddata('loadAllSheets');
    if (storedLoadAllSheets !== null && storedLoadAllSheets !== undefined) {
        mkPlayer.loadAllSheets = storedLoadAllSheets;
    }

    // 读取本地存储的 只看热门评论设置
    var storedHotCommentsOnly = playerReaddata('hotCommentsOnly');
    if (storedHotCommentsOnly !== null && storedHotCommentsOnly !== undefined) {
        mkPlayer.hotCommentsOnly = storedHotCommentsOnly;
    }

    // 读取推荐服务配置
    var storedRecommendDomain = playerReaddata('recommendDomain');
    if (storedRecommendDomain !== null && storedRecommendDomain !== undefined) {
        mkPlayer.recommendDomain = storedRecommendDomain;
    }
    var storedRecommendToken = playerReaddata('recommendToken');
    if (storedRecommendToken !== null && storedRecommendToken !== undefined) {
        mkPlayer.recommendToken = storedRecommendToken;
    }

    // 读取智能推荐默认搜索源
    var storedRecommendSource = playerReaddata('recommendSource');
    if (typeof storedRecommendSource === 'string' && storedRecommendSource.trim()) {
        mkPlayer.recommendSource = storedRecommendSource.trim();
    }

    // 读取推荐时参考的收藏数量
    var storedRecommendFavCount = playerReaddata('recommendFavCount');
    if (storedRecommendFavCount !== null && storedRecommendFavCount !== undefined) {
        var parsedFavCount = parseInt(storedRecommendFavCount, 10);
        if (!isNaN(parsedFavCount) && parsedFavCount > 0) {
            mkPlayer.recommendFavCount = parsedFavCount;
        }
    }

    // 读取“检测收藏”重试次数（范围 1~5）
    var storedCheckRetry = playerReaddata('checkRetry');
    if (storedCheckRetry !== null && storedCheckRetry !== undefined) {
        var parsedCheckRetry = parseInt(storedCheckRetry, 10);
        if (!isNaN(parsedCheckRetry)) {
            if (parsedCheckRetry < 1) parsedCheckRetry = 1;
            if (parsedCheckRetry > 5) parsedCheckRetry = 5;
            mkPlayer.checkRetry = parsedCheckRetry;
        }
    }

    // 读取本地存储的背景设置
    var storedBgConfig = playerReaddata('bgConfig');
    if (storedBgConfig !== null && storedBgConfig !== undefined) {
        mkPlayer.bgConfig = storedBgConfig;
    }

    // 检查是否需要密码验证
    if (localStorage.getItem('mkplayer_authenticated') === 'true') {
        $('#password-overlay').hide();
    } else {
        $('#password-overlay').show();
    }

    $('#password-submit').on('click', function() {
        checkPassword();
    });

    $('#password-input').on('keypress', function(e) {
        if (e.which == 13) { // Enter 键
            checkPassword();
        }
    });

    function checkPassword() {
        const inputPassword = $('#password-input').val();
        if (!inputPassword) {
            $('#password-error').text('请输入密码').fadeIn(200).delay(1500).fadeOut(200);
            return;
        }

        // 调用服务端进行密码校验
        $.ajax({
            type: mkPlayer.method,
            url: mkPlayer.api,
            data: 'types=auth&password=' + encodeURIComponent(inputPassword),
            dataType: mkPlayer.dataType,
            success: function(jsonData) {
                if (jsonData && jsonData.success) {
                    localStorage.setItem('mkplayer_authenticated', 'true');
                    $('#password-overlay').fadeOut(300, function() {
                        $(this).remove(); // 移除覆盖层
                    });

                    // 密码正确后显示公告（若启用）
                    if (mkPlayer.placard) {
                        layui.use('layer', function(){
                            var layer = layui.layer;
                            layer.config({
                                shade: [0.25,'#000'],
                                shadeClose: true
                            });
                            layer.open({
                                btn: ['我知道了'],
                                title: '公告',
                                maxWidth: 320,
                                content: $('#layer-placard-box').html()
                            });
                        });
                    }
                } else {
                    var msg = (jsonData && jsonData.message) ? jsonData.message : '密码错误，请重试。';
                    $('#password-error').text(msg).fadeIn(200).delay(1500).fadeOut(200);
                    $('#password-input').val(''); // 清空输入框
                }
            },
            error: function(XMLHttpRequest, textStatus, errorThrown) {
                var msg = '认证失败 - ' + XMLHttpRequest.status;
                $('#password-error').text(msg).fadeIn(200).delay(2000).fadeOut(200);
            }
        });
    }
});






/*******************************************************
 * 以下内容是播放器核心文件，不建议进行修改，否则可能导致播放器无法正常使用!
 *
 * 哈哈，吓唬你的！想改就改呗！不过建议修改之前先【备份】,要不然改坏了弄不好了。
 ******************************************************/

// 存储全局变量
var rem = [];

// 音频错误处理函数
function logUnplayableMusic(music, reason, err) {
    try {
        // 去重：NotSupportedError catch + audio error 可能会连续触发两次
        var key = '';
        try {
            if (music) {
                key = String(music.source || '') + ':' + String(music.id || '') + ':' + String(music.url || '');
            } else {
                key = 'unknown';
            }
        } catch (e0) {
            key = 'unknown';
        }

        var now = Date.now();
        if (typeof rem !== 'undefined') {
            if (!rem._lastUnplayable) rem._lastUnplayable = {};
            if (rem._lastUnplayable.key === key && (now - (rem._lastUnplayable.ts || 0) < 1500)) {
                return;
            }
            rem._lastUnplayable.key = key;
            rem._lastUnplayable.ts = now;
        }

        var title = '';
        if (music) {
            title = (music.artist ? (music.artist + ' - ') : '') + (music.name || '');
        }
        console.error('[播放失败] ' + (reason || 'unknown') + (title ? (' | ' + title) : ''));
        if (music) {
            console.error('[播放失败] source/id:', music.source, music.id);
            console.error('[播放失败] url:', music.url);
        }
        if (err) {
            console.error('[播放失败] error:', err);
        }
    } catch (e) {
        // ignore
    }
}

function audioErr() {
    // 没播放过，直接跳过
    if(rem.playlist === undefined) return true;

    // 打印播放失败的资源链接，方便排查
    try {
        var m = (typeof rem !== 'undefined') ? rem.curMusic : null;
        var mediaErr = null;
        try {
            if (rem && rem.audio && rem.audio[0] && rem.audio[0].error) {
                mediaErr = rem.audio[0].error;
            }
        } catch (e1) {}
        logUnplayableMusic(m, 'audio-error', mediaErr);
    } catch (e2) {}

    if(rem.errCount > 10) { // 连续播放失败的歌曲过多
        layer.msg('似乎出了点问题~播放已停止');
        console.error('播放失败次数过多，自动停止播放 (errCount > 10)');
        rem.errCount = 0;
    } else {
        rem.errCount++;     // 记录连续播放失败的歌曲数目
        layer.msg('当前歌曲播放失败，自动播放下一首');
        console.warn('当前歌曲播放失败，正在自动尝试下一首... (errCount: ' + rem.errCount + ')');

        // 播放失败时不从列表中移除，只是自动切换下一首
        nextMusic();
    }
}

// 点击暂停按钮的事件
function pause() {
    if(rem.paused === false) {  // 之前是播放状态
        rem.audio[0].pause();  // 暂停
    } else {
        // 第一次点播放
        if(rem.playlist === undefined) {
            rem.playlist = rem.dislist;

            // For collections list (dislist == -1), we should not copy from musicList[-1]
            if(rem.dislist != -1 && musicList[rem.dislist] && musicList[rem.dislist].item) {
                // 使用深拷贝，避免与原播放列表共享同一数组导致索引、显示错乱
                try {
                    musicList[1].item = JSON.parse(JSON.stringify(musicList[rem.dislist].item));
                } catch (e) {
                    // 回退为浅拷贝
                    musicList[1].item = musicList[rem.dislist].item.slice ? musicList[rem.dislist].item.slice() : musicList[rem.dislist].item;
                }
                // 正在播放 列表项已发生变更，进行保存
                playerSavedata('playing', musicList[1].item);   // 保存正在播放列表
            }
            // For collections, the music is already added to musicList[1] by double-click handler

            // 优先使用上次播放的索引进行自动播放
            var startIndex = playerReaddata('playid');
            if (typeof startIndex !== 'number' || isNaN(startIndex)) startIndex = 0;
            if (!musicList[1] || !musicList[1].item || startIndex < 0 || startIndex >= musicList[1].item.length) {
                startIndex = 0;
            }
            listClick(startIndex);
        } else {
            var playPromise = rem.audio[0].play();
            if (playPromise !== undefined) {
                playPromise.then(function() {
                    // 播放成功
                }).catch(function(error) {
                    // 捕获并忽略 AbortError
                    if (error.name === 'AbortError') {
                        console.log('Playback was interrupted by a new action.');
                    } else {
                        console.error('Playback error:', error);
                    }
                });
            }
        }
    }
}

// 循环顺序
// 参数：order 1=单曲循环 2=列表循环 3=随机播放
// 说明：仅负责刷新按钮样式与提示文案（不弹 toast）
function applyOrderUI(order) {
    var orderDiv = $(".btn-order");
    orderDiv.removeClass();

    switch(order) {
        case 1:
            orderDiv.addClass("player-btn btn-order btn-order-single");
            orderDiv.attr("title", "单曲循环");
            break;
        case 3:
            orderDiv.addClass("player-btn btn-order btn-order-random");
            orderDiv.attr("title", "随机播放");
            break;
        case 2:
        default:
            orderDiv.addClass("player-btn btn-order btn-order-list");
            orderDiv.attr("title", "列表循环");
            break;
    }
}

function orderChange() {
    var orderDiv = $(".btn-order");
    orderDiv.removeClass();
    switch(rem.order) {
        case 1:     // 单曲循环 -> 列表循环
            orderDiv.addClass("player-btn btn-order btn-order-list");
            orderDiv.attr("title", "列表循环");
            layer.msg("列表循环");
            rem.order = 2;
            break;

        case 3:     // 随机播放 -> 单曲循环
            orderDiv.addClass("player-btn btn-order btn-order-single");
            orderDiv.attr("title", "单曲循环");
            layer.msg("单曲循环");
            rem.order = 1;
            break;

        // case 2:
        default:    // 列表循环(其它) -> 随机播放
            orderDiv.addClass("player-btn btn-order btn-order-random");
            orderDiv.attr("title", "随机播放");
            layer.msg("随机播放");
            rem.order = 3;
    }

    // 持久化播放方式：刷新页面后保持一致
    try {
        playerSavedata('order', rem.order);
    } catch(e) {}
}

// 播放
function audioPlay() {
    rem.paused = false;     // 更新状态（未暂停）
    refreshList();      // 刷新状态，显示播放的波浪
    $(".btn-play").addClass("btn-state-paused");        // 恢复暂停

    if((mkPlayer.dotshine === true && !rem.isMobile) || (mkPlayer.mdotshine === true && rem.isMobile)) {
        $("#music-progress .mkpgb-dot").addClass("dot-move");   // 小点闪烁效果
    }

    // 获取当前播放的歌曲信息（统一以“正在播放”列表 musicList[1] 为准）
    if(rem.playid === undefined ||
       !musicList[1] || !musicList[1].item ||
       !musicList[1].item[rem.playid]) {
        console.error('播放信息错误，无法获取当前歌曲信息');
        return;
    }
    var music = musicList[1].item[rem.playid];   // 获取当前播放的歌曲信息（以播放队列为准）
    var msg = " 正在播放: " + music.name + " - " + music.artist;  // 改变浏览器标题

    // 清除定时器
    if (rem.titflash !== undefined )
    {
        clearInterval(rem.titflash);
    }
    // 标题滚动
    titleFlash(msg);

}
// 标题滚动
function titleFlash(msg) {

    // 截取字符
    var tit = function() {
        msg = msg.substring(1,msg.length)+ msg.substring(0,1);
        document.title = msg;
    };
    // 设置定时间 300ms滚动
    rem.titflash = setInterval(function(){tit()}, 300);
}
// 暂停
function audioPause() {
    rem.paused = true;      // 更新状态（已暂停）

    $(".list-playing").removeClass("list-playing");        // 移除其它的正在播放

    $(".btn-play").removeClass("btn-state-paused");     // 取消暂停

    $("#music-progress .dot-move").removeClass("dot-move");   // 小点闪烁效果

     // 清除定时器
    if (rem.titflash !== undefined )
    {
        clearInterval(rem.titflash);
    }
    document.title = rem.webTitle;    // 改变浏览器标题
}

// 播放上一首歌
function prevMusic() {
    playList(rem.playid - 1);
}

// 播放下一首歌
function nextMusic() {
    switch (rem.order ? rem.order : 1) {
        case 1:
        case 2:
            playList(rem.playid + 1);
        break;
        case 3:
            if (musicList[1] && musicList[1].item.length) {
                var id = parseInt(Math.random() * musicList[1].item.length);
                playList(id);
            }
        break;
        default:
            playList(rem.playid + 1);
        break;
    }
}
// 自动播放时的下一首歌
function autoNextMusic() {
    if(rem.order && rem.order === 1) {
        playList(rem.playid);
    } else {
        nextMusic();
    }
}

// 歌曲时间变动回调函数
function updateProgress(){
    // 暂停状态不管
    if(rem.paused !== false) return true;
    // 同步进度条
	music_bar.goto(rem.audio[0].currentTime / rem.audio[0].duration);
    // 同步歌词显示	
	scrollLyric(rem.audio[0].currentTime);
}

// 显示的列表中的某一项点击后的处理函数
// 参数：歌曲在列表中的编号
function listClick(no) {
    // 人工点播切歌时清零连续跳过计数
    rem.skipVipCount = 0;
    // 记录要播放的歌曲的id
    var tmpid = no;

    // 调试信息输出
    if(mkPlayer.debug) {
        if(rem.dislist >= 0 && musicList[rem.dislist] && musicList[rem.dislist].item && musicList[rem.dislist].item[no]) {
            console.log("点播了列表中的第 " + (no + 1) + " 首歌 " + musicList[rem.dislist].item[no].name);
        } else if(rem.dislist == -1) {
            // For collections list, we can get the name from the DOM or skip the message
            console.log("点播了收藏列表中的第 " + (no + 1) + " 首歌");
        }
    }

    // 搜索列表的歌曲要额外处理
    if(rem.dislist === 0) {

        // 没播放过
        if(rem.playlist === undefined) {
            rem.playlist = 1;   // 设置播放列表为 正在播放 列表
            rem.playid = musicList[1].item.length - 1;  // 临时设置正在播放的曲目为 正在播放 列表的最后一首
        }

        // 获取选定歌曲的信息
        var tmpMusic = musicList[0].item[no];


        // 查找当前的播放列表中是否已经存在这首歌
        for(var i=0; i<musicList[1].item.length; i++) {
            if(musicList[1].item[i].id == tmpMusic.id && musicList[1].item[i].source == tmpMusic.source) {
                tmpid = i;
                playList(tmpid);    // 找到了直接播放
                return true;    // 退出函数
            }
        }


        // 将点击的这项追加到正在播放的条目的下方
        musicList[1].item.splice(rem.playid + 1, 0, tmpMusic);
        tmpid = rem.playid + 1;

        // 正在播放 列表项已发生变更，进行保存
        playerSavedata('playing', musicList[1].item);   // 保存正在播放列表
    } else if(rem.dislist != -1) {    // 普通列表 (excluding collections)
        // 与之前不是同一个列表了（在播放别的列表的歌曲）或者是首次播放
        // 或者当前是收藏列表（用户要求：点击收藏列表歌曲时总是重新加载列表，避免播放列表状态不一致）
        var currentList = musicList[rem.dislist];
        var isCollection = (currentList && currentList.id === 'collections');
        var isRecommendList = (currentList && currentList.id === 'recommend_playlist');
        var shouldReloadRecommendList = isRecommendList && currentList._recommendDirty === true;
        if((rem.dislist !== rem.playlist && rem.dislist !== 1) || isCollection || rem.playlist === undefined || shouldReloadRecommendList) {
            rem.playlist = rem.dislist;     // 记录正在播放的列表
            // 使用深拷贝，避免与原播放列表共享同一数组导致索引、显示错乱
            try {
                musicList[1].item = JSON.parse(JSON.stringify(musicList[rem.playlist].item));
            } catch (e) {
                // 回退为浅拷贝
                musicList[1].item = musicList[rem.playlist].item.slice ? musicList[rem.playlist].item.slice() : musicList[rem.playlist].item;
            }
            if (isRecommendList) {
                currentList._recommendDirty = false;
            }

            // 正在播放 列表项已发生变更，进行保存
            playerSavedata('playing', musicList[1].item);   // 保存正在播放列表

            // 刷新正在播放的列表的动画
            refreshSheet();     // 更改正在播放的列表的显示
        }
    } else { // Collections list
        // For collections, the music is already added to list 1 by the double-click handler
        // So we just need to make sure playlist is set correctly and use the current list
        if(rem.playlist === undefined) {
            rem.playlist = 1; // Set to playing list
        }
    }

    playList(tmpid);

    return true;
}

// 播放正在播放列表中的歌曲
// 参数：歌曲在列表中的ID
function playList(id) {
    // 第一次播放
    if(rem.playlist === undefined) {
        pause();
        return true;
    }

    // 没有歌曲，跳出
    if(musicList[1].item.length <= 0) return true;

    // ID 范围限定
    if(id >= musicList[1].item.length) id = 0;
    if(id < 0) id = musicList[1].item.length - 1;

    // 记录正在播放的歌曲在正在播放列表中的 id
    rem.playid = id;
    // 记录最后一次播放的索引，便于刷新后自动定位
    try { playerSavedata('playid', rem.playid); } catch(e) {}

    // 强制将歌曲url清空，以防止歌曲url过期
    musicList[1].item[id].url = "";

    // 如果链接为空，则 ajax 获取数据后再播放
    if(musicList[1].item[id].url === null || musicList[1].item[id].url === "") {
        ajaxUrl(musicList[1].item[id], play);
    } else {
        play(musicList[1].item[id]);
    }
}

// 初始化 Audio
function initAudio() {
    rem.audio = $('<audio></audio>').appendTo('body');

    // 应用初始音量
    rem.audio[0].volume = volume_bar.percent;
    // 绑定歌曲进度变化事件
    rem.audio[0].addEventListener('timeupdate', updateProgress);   // 更新进度
    rem.audio[0].addEventListener('play', audioPlay); // 开始播放了
    rem.audio[0].addEventListener('pause', audioPause);   // 暂停
    $(rem.audio[0]).on('ended', autoNextMusic);   // 播放结束
    rem.audio[0].addEventListener('error', audioErr);   // 播放器错误处理
}


// 播放音乐
// 参数：要播放的音乐数组
function play(music) {
    // 记录当前尝试播放的歌曲，便于在 audioErr() 中打印失败链接
    try { rem.curMusic = music; } catch (e0) {}

    // 调试信息输出
    if(mkPlayer.debug) {
        console.log('开始播放 - ' + music.name);

        console.info('id: "' + music.id + '",\n' +
        'name: "' + music.name + '",\n' +
        'artist: "' + music.artist + '",\n' +
        'album: "' + music.album + '",\n' +
        'source: "' + music.source + '",\n' +
        'url_id: "' + music.url_id + '",\n' +
        'pic_id: "' + music.pic_id + '",\n' +
        'lyric_id: "' + music.lyric_id + '",\n' +
        'pic: "' + music.pic + '",\n' +
        'url: "' + music.url + '"');
    }

    // 遇到错误播放下一首歌
    if(music.url == "err") {
        audioErr(); // 调用错误处理函数
        return false;
    }

    addHis(music);  // 添加到播放历史

    // 如果当前主界面显示的是播放历史，那么还需要刷新列表显示
    if(rem.dislist == 2 && rem.playlist !== 2) {
        loadList(2);
    } else {
        refreshList();  // 更新列表显示
    }

    try {
        if (!rem.isMobile && mkPlayer.comments) {
            comments(music);
        }



        rem.audio[0].pause();
        rem.audio.attr('src', music.url);
        
        var playPromise = rem.audio[0].play();
        if (playPromise !== undefined) {
            playPromise.then(function() {
                // 播放成功
            }).catch(function(error) {
                // 捕获并忽略 AbortError
                if (error.name === 'AbortError') {
                    console.log('Playback was interrupted by a new action.');
                } else if (error.name === 'NotSupportedError') {
                    logUnplayableMusic(music, 'NotSupportedError', error);
                    audioErr(); // 调用错误处理函数，触发自动播放下一首
                } else {
                    console.error('Playback error:', error);
                }
            });
        }
        $(rem.audio[0]).off('canplaythrough.skipVip').one('canplaythrough.skipVip', function() {
            var dur = rem.audio[0].duration;
            if (dur >= 90) {
                rem.skipVipCount = 0;
                return;
            }
            if (mkPlayer.skipVip && dur > 0 && dur < 90) { // 仅对有效时长且短于 90 秒的试听版自动跳过
                rem.audio[0].pause();
                var listLen = (musicList[1] && musicList[1].item) ? musicList[1].item.length : 0;
                rem.skipVipCount = (rem.skipVipCount || 0) + 1;
                var maxSkips = Math.max(1, Math.min(listLen, 10));

                // 只在"正在播放"列表时从列表中移除这首歌
                if (rem.dislist === 1 && rem.playid !== undefined && listLen > 0 && rem.playid < listLen) {
                    layer.msg('歌曲无法播放已自动跳过');
                    musicList[1].item.splice(rem.playid, 1);
                    playerSavedata('playing', musicList[1].item);
                    $('.list-item[data-no="' + rem.playid + '"]').remove();
                    $('.list-item').each(function() {
                        var currentDataNo = parseInt($(this).attr('data-no'));
                        if (!isNaN(currentDataNo) && currentDataNo > rem.playid) {
                            var newDataNo = currentDataNo - 1;
                            $(this).attr('data-no', newDataNo);
                            $(this).find('.list-num').text(newDataNo + 1);
                            $(this).find('.list-menu').attr('data-no', newDataNo);
                        }
                    });
                    refreshList();
                    if (musicList[1].item.length > 0 && rem.skipVipCount <= maxSkips) {
                        if (rem.playid >= musicList[1].item.length) {
                            rem.playid = 0;
                        }
                        playList(rem.playid);
                    } else if (musicList[1].item.length === 0) {
                        rem.skipVipCount = 0;
                        rem.playlist = undefined;
                        rem.playid = undefined;
                        rem.mainList.html('');
                        addListhead();
                        addListbar("nodata");
                    } else {
                        rem.skipVipCount = 0;
                        layer.msg('连续跳过多首短曲，已暂停自动跳过');
                    }
                    return;
                } else {
                    // 非播放列表视图下，仅 1 首歌或连续跳过达上限时停止跳转，避免无限切歌死循环
                    if (listLen <= 1 || rem.skipVipCount >= maxSkips) {
                        rem.skipVipCount = 0;
                        layer.msg('列表内歌曲均为试听短曲，已停止自动跳过');
                        return;
                    }
                    layer.msg('歌曲无法播放已自动跳过');
                    // 单曲循环模式下调用 autoNextMusic 会死循环重播当前短曲，强制切下一首
                    if (rem.order === 1) {
                        nextMusic();
                    } else {
                        autoNextMusic();
                    }
                    return;
                }
            }
        });
    } catch(e) {
        audioErr(); // 调用错误处理函数
        return;
    }

    rem.errCount = 0;   // 连续播放失败的歌曲数归零
    music_bar.goto(0);  // 进度条强制归零
    changeCover(music);    // 更新封面展示
    ajaxLyric(music, lyricCallback);     // ajax加载歌词
    music_bar.lock(false);  // 取消进度条锁定
}


// 我的要求并不高，保留这一句版权信息可好？
// 保留了，你不会损失什么；而保留版权，是对作者最大的尊重。
// console.info('欢迎使用 MKOnlinePlayer!\n当前版本：'+mkPlayer.version+' \n作者：mengkun(https://mkblog.cn)\n歌曲来源于各大音乐平台\nGithub：https://github.com/mengkunsoft/MKOnlineMusicPlayer');

// 音乐进度条拖动回调函数
function mBcallback(newVal) {
    // 检查音频对象是否有效以及 duration 是否可用
    if (!rem.audio[0] || !rem.audio[0].duration || isNaN(rem.audio[0].duration) || !isFinite(rem.audio[0].duration) ||
        isNaN(newVal) || !isFinite(newVal)) {
        return; // 无效参数，直接返回
    }

    var newTime = rem.audio[0].duration * newVal;
    // 应用新的进度
    rem.audio[0].currentTime = newTime;
    refreshLyric(newTime);  // 强制滚动歌词到当前进度
}

// 音量条变动回调函数
// 参数：新的值
function showVolumeToast(val) {
    try {
        if (typeof rem === 'undefined') return;

        // 拖动时会高频触发，这里做一个轻量节流，避免疯狂闪烁
        var now = Date.now();
        if (!rem._volumeToast) rem._volumeToast = {};

        var $toast = $('#mkplayer-volume-toast');
        if (!$toast.length) {
            $toast = $('<div id="mkplayer-volume-toast"></div>').css({
                position: 'fixed',
                top: '50%',
                left: '50%',
                transform: 'translate(-50%, -50%)',
                padding: '6px 12px',
                'border-radius': '999px',
                background: 'rgba(0, 0, 0, 0.72)',
                color: '#fff',
                'font-size': '12px',
                'line-height': '18px',
                'z-index': 2147483647,
                display: 'none',
                'pointer-events': 'none',
                'box-shadow': '0 4px 12px rgba(0,0,0,.18)'
            });
            $('body').append($toast);
        }

        rem._volumeToast.pending = val;
        if (rem._volumeToast.timer) {
            clearTimeout(rem._volumeToast.timer);
            rem._volumeToast.timer = null;
        }

        var last = rem._volumeToast.lastTs || 0;
        var delay = (now - last < 80) ? 80 : 0;
        rem._volumeToast.timer = setTimeout(function(){
            try {
                var v = (rem._volumeToast && typeof rem._volumeToast.pending === 'number') ? rem._volumeToast.pending : val;
                var volText = '音量：' + Math.round(v * 100) + '%';
                $toast.text(volText).stop(true, true).fadeIn(80);
                if (rem._volumeToast.hideTimer) {
                    clearTimeout(rem._volumeToast.hideTimer);
                }
                rem._volumeToast.hideTimer = setTimeout(function() {
                    $toast.fadeOut(120);
                }, 600);
                rem._volumeToast.lastTs = Date.now();
            } catch (e2) {}
        }, delay);
    } catch (e) {}
}

function vBcallback(newVal) {
    if(rem.audio[0] !== undefined) {   // 音频对象已加载则立即改变音量
        rem.audio[0].volume = newVal;
    }

    if($(".btn-quiet").is('.btn-state-quiet')) {
        $(".btn-quiet").removeClass("btn-state-quiet");     // 取消静音
    }

    if(newVal === 0) $(".btn-quiet").addClass("btn-state-quiet");

    playerSavedata('volume', newVal); // 存储音量信息

    // 拖动/点击音量条时显示提示
    showVolumeToast(newVal);
}

// 下面是进度条处理
var initProgress = function(){
    // 初始化播放进度条
    music_bar = new mkpgb("#music-progress", 0, mBcallback);
    music_bar.lock(true);   // 未播放时锁定不让拖动
    // 初始化音量设定
    var tmp_vol = playerReaddata('volume');
    tmp_vol = (tmp_vol != null)? tmp_vol: (rem.isMobile? 1: mkPlayer.volume);
    if(tmp_vol < 0) tmp_vol = 0;    // 范围限定
    if(tmp_vol > 1) tmp_vol = 1;
    if(tmp_vol == 0) $(".btn-quiet").addClass("btn-state-quiet"); // 添加静音样式
    volume_bar = new mkpgb("#volume-progress", tmp_vol, vBcallback);
};

// mk进度条插件
// 进度条框 id，初始量，回调函数
mkpgb = function(bar, percent, callback){
    this.bar = bar;
    this.percent = percent;
    this.callback = callback;
    this.locked = false;
    this.init();
};

mkpgb.prototype = {
    // 进度条初始化
    init : function(){
        var mk = this,mdown = false;
        // 加载进度条html元素
        $(mk.bar).html('<div class="mkpgb-bar"></div><div class="mkpgb-cur"></div><div class="mkpgb-dot"></div>');
        // 获取偏移量
        mk.minLength = $(mk.bar).offset().left;
        mk.maxLength = $(mk.bar).width() + mk.minLength;
        // 窗口大小改变偏移量重置
        $(window).resize(function(){
            mk.minLength = $(mk.bar).offset().left;
            mk.maxLength = $(mk.bar).width() + mk.minLength;
        });
        // 监听小点的鼠标按下事件
        $(mk.bar + " .mkpgb-dot").mousedown(function(e){
            e.preventDefault();    // 取消原有事件的默认动作
        });
        // 监听进度条整体的鼠标按下事件
        $(mk.bar).mousedown(function(e){
            if(!mk.locked) mdown = true;
            barMove(e);
        });
        // 监听鼠标移动事件，用于拖动
        $("html").mousemove(function(e){
            barMove(e);
        });
        // 监听鼠标弹起事件，用于释放拖动
        $("html").mouseup(function(e){
            mdown = false;
        });

        function barMove(e) {
            if(!mdown) return;
            var percent = 0;
            if(e.clientX < mk.minLength){
                percent = 0;
            }else if(e.clientX > mk.maxLength){
                percent = 1;
            }else{
                percent = (e.clientX - mk.minLength) / (mk.maxLength - mk.minLength);
            }
            mk.callback(percent);
            mk.goto(percent);
            return true;
        }

        mk.goto(mk.percent);

        return true;
    },
    // 跳转至某处
    goto : function(percent) {
        if(percent > 1) percent = 1;
        if(percent < 0) percent = 0;
        this.percent = percent;
        $(this.bar + " .mkpgb-dot").css("left", (percent*100) +"%");
        $(this.bar + " .mkpgb-cur").css("width", (percent*100)+"%");
        return true;
    },
    // 锁定进度条
    lock : function(islock) {
        if(islock) {
            this.locked = true;
            $(this.bar).addClass("mkpgb-locked");
        } else {
            this.locked = false;
            $(this.bar).removeClass("mkpgb-locked");
        }
        return true;
    }
};

document.onkeydown = function showkey(e) {
    var key = e.keyCode || e.which || e.charCode;
    var ctrl = e.ctrlKey || e.metaKey;
    var isFocus = $('input,textarea').is(":focus") || (e && e.target && (e.target.isContentEditable === true));

    // Cmd/Ctrl + ↑/↓：最小步进微调音量（避免滚动/跳转默认行为）
    if (ctrl && (key == 38 || key == 40) && !isFocus) {
        try {
            // 最小微调步进：1%
            var step = 0.01;
            var cur = 0;
            if (typeof volume_bar !== 'undefined' && volume_bar && typeof volume_bar.percent === 'number') {
                cur = volume_bar.percent;
            } else if (rem && rem.audio && rem.audio[0] && typeof rem.audio[0].volume === 'number') {
                cur = rem.audio[0].volume;
            }
            var next = cur + (key == 38 ? step : -step);
            // 规整到 2 位小数，减少浮点抖动
            next = Math.round(next * 100) / 100;
            if (next > 1) next = 1;
            if (next < 0) next = 0;

            // 同步音量与 UI
            if (typeof vBcallback === 'function') {
                vBcallback(next);
            } else if (rem && rem.audio && rem.audio[0] !== undefined) {
                rem.audio[0].volume = next;
                try { playerSavedata('volume', next); } catch (e2) {}
            }
            if (typeof volume_bar !== 'undefined' && volume_bar && typeof volume_bar.goto === 'function') {
                volume_bar.goto(next);
            }

            // 提示当前音量（避免用户无感知）
            showVolumeToast(next);

            if (e && typeof e.preventDefault === 'function') e.preventDefault();
            return false;
        } catch (err) {
            // ignore
        }
    }
    if (ctrl && key == 37 && !isFocus) playList(rem.playid - 1);    // Ctrl+左方向键 切换上一首歌
    if (ctrl && key == 39 && !isFocus) playList(rem.playid + 1);    // Ctrl+右方向键 切换下一首歌
    if (key == 32 && !isFocus) {
        if (e && typeof e.preventDefault === 'function') e.preventDefault();
        pause();         // 空格键 播放/暂停歌曲
        return false;
    }
}

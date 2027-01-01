# MKOnlineMusicPlayer — 腾讯云 EdgeOne Pages 版

零服务器托管方案，使用 **EdgeOne Pages + Edge Functions + EdgeOne KV** 完整替代原 PHP 后端（`api.php`），100% 兼容现有 Web 前端与 Android 客户端服务端模式。

## 为什么选 EdgeOne Pages？

- 绑定**已备案域名并开启中国内地加速**时，边缘函数运行在国内节点，对网易云、QQ 音乐、酷狗、酷我、B 站音频的地区版权兼容度明显优于海外边缘节点。
- 静态资源（`dist/`）与边缘函数（`edge-functions/`）同域托管，无需维护服务器与 Nginx。

## 目录说明

- `edgeone.json`：EdgeOne Pages 构建设定（`buildCommand: npm run build`、`outputDirectory: ./dist`、`/api.php → /api` rewrite）。
- `edge-functions/api.js` 与 `edge-functions/[[default]].js`：由 `npm run build` 从 `src/` 编译生成的零依赖单文件 ESM 边缘函数，同时兼容 rewrite 路由与直接回落 `/api.php`。
- `src/`：TypeScript 完整源码（纯 Web Standards，零 Node 依赖）。

## 快速部署（EdgeOne Pages 控制台）

1. 在腾讯云 EdgeOne Pages 控制台新建项目，连接本 Git 仓库：
   - **根目录（Root Directory）**：`edgeone`
   - **构建命令（Build Command）**：`npm run build`
   - **输出目录（Output Directory）**：`dist`
2. **绑定 KV 存储（持久化收藏）**：
   - 在项目设置 → **KV 存储** 中创建并绑定一个命名空间；
   - **变量名（Variable Name）** 务必填写：`MK_KV`（边缘函数会自动识别全局变量 `MK_KV` 与 `context.env.MK_KV`）。
3. **配置环境变量（可选）**：
   - `MKPLAYER_PASSWORD`：登录密码（默认 `123456`）
   - `NETEASE_COOKIE`：可选，填入网易云 Cookie
   - `GD_MUSIC_API`：可选，自定义 GD 音乐台接口地址（默认 `https://music-api.gdstudio.xyz/api.php`）
   - `MUSIC_SOURCES`：可选，自定义下发的搜索源 JSON 数组
   - `CACHE_TTL_SECONDS`：可选，搜索/歌词 KV 缓存秒数（默认 `0` 以避免消耗 KV 写入配额与积累过期键；需要缓存时可设为 `600`）
4. 点击部署。部署完成后：
   - Web 端直接打开分配的域名或自定义域名即可使用；
   - Android 端在「设置 → 服务端模式」中直接填入该域名即可（无需改路径）。

## 使用 EdgeOne CLI 本地调试与部署

```bash
cd edgeone
npm install
npm i -g edgeone

# 关联云端项目（拉取 KV 与环境变量）
edgeone makers link

# 本地预览
npm run dev

# 手动部署（中国大陆节点）
npm run deploy -- -a chinese-mainland
```

## 迁移原 PHP 服务器的收藏数据

```bash
node scripts/export-migration.mjs ../collections/collections.json ../collections/removed.json
```

脚本会生成 `migration-edgeone-kv.json`，将其中 `mkplayer:collections` 与 `mkplayer:removed` 两个键的值写入绑定的 `MK_KV` 命名空间即可。

## 注意事项

- EdgeOne KV 存在约 60 秒的全球最终一致性缓存，短时间内在多设备高频修改收藏可能有轻微同步延迟。
- 如果希望最大化节省 KV 写入配额，建议把环境变量 `CACHE_TTL_SECONDS` 设为 `0`（此时 KV 仅在收藏变更时写入，B 站音频链接仍由进程内热缓存负责）。

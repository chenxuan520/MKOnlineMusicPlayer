# MKOnlineMusicPlayer — Cloudflare Workers 版

零服务器、免备案，使用 **Cloudflare Workers + Static Assets + D1（或 KV）** 完整替代原 PHP 后端（`api.php`），100% 兼容现有 Web 前端与 Android 客户端服务端模式。

## 能力对照

- **全 8 音源 + 聚合搜索**：`聚合(all)`、`网易云`、`QQ音乐`、`JOOX`、`B站`、`酷狗`、`酷我`、`Audius`、`网易云·GD`，聚合搜索采用 `Promise.allSettled` 并发检索 + 反 DJ/Live/变速打分排序。
- **B 站音轨零拷贝流式代理**：`api.php?types=bili_stream&id=BV...` 自动附带 `Referer`、透传 `Range` 拖动进度条，严格校验 BV 号与 3 跳重定向白名单。
- **收藏持久化**：优先使用强一致性 **Cloudflare D1**（SQLite），其次自动适配 **Cloudflare KV**，支持增删、排序、失效记录与原位「搜同款」替换。
- **前端与 Android 开箱即用**：Worker 通过 `run_worker_first = ["/api.php", "/api", "/api/*"]` 拦截请求，Web 与 Android 服务端模式只需填入部署后的域名即可，无需改代码。

## 快速部署（CLI）

```bash
cd cloudflare
npm install
```

### 1. 绑定存储（推荐 D1）

```bash
# 创建 D1 数据库
npx wrangler d1 create mkplayer-db
```

将输出的 `database_id` 取消注释填入 `wrangler.toml` 中的 `[[d1_databases]]` 段，然后初始化表结构（运行时也会自动兜底建表）：

```bash
npx wrangler d1 execute mkplayer-db --remote --file=./schema.sql
```

> 如偏好 KV，改用 `npx wrangler kv namespace create MK_KV`，把 `id` 填入 `wrangler.toml` 的 `[[kv_namespaces]]` 即可。

### 2. 配置密码与可选环境变量

修改 `wrangler.toml` 中的 `MKPLAYER_PASSWORD`，或使用 Secret 加密存放：

```bash
npx wrangler secret put MKPLAYER_PASSWORD
npx wrangler secret put NETEASE_COOKIE   # 可选：网易云 Cookie
```

### 3. 本地预览与一键上线

```bash
# 本地启动（自动同步根目录静态资源到 ./public）
npm run dev

# 部署到 Cloudflare
npm run deploy
```

## Git 集成自动部署

在 Cloudflare Dashboard → **Workers & Pages** → **Create** → 连接本仓库：
- **Root directory**：`cloudflare`
- **Build command**：`npm run sync-assets`
- **Deploy command**：`npx wrangler deploy`
- 在 Worker 设置中绑定 D1（变量名 `DB`）或 KV（变量名 `MK_KV`）即可。

## 迁移原 PHP 服务器的收藏数据

```bash
node scripts/export-migration.mjs ../collections/collections.json ../collections/removed.json

# 导入到 D1
npx wrangler d1 execute mkplayer-db --remote --file=./migration-d1.sql

# 或导入到 KV
npx wrangler kv bulk put --binding=MK_KV ./migration-kv.json
```

## 注意事项

- Cloudflare Workers 出口为海外边缘节点：推荐将 `JOOX`、`聚合`、`Audius` 作为主力音源；部分仅限中国内地版权的网易云/B站曲目可能受地区版权限制。
- 可通过环境变量 `MUSIC_SOURCES`（JSON 数组）随时调整前端与 Android 下发的默认搜索源顺序。

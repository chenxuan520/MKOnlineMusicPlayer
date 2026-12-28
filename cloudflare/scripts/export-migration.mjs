#!/usr/bin/env node
/**
 * 将原 PHP 服务器的 collections/collections.json（与可选 removed.json）
 * 转换为 Cloudflare D1 SQL 导入脚本或 Wrangler KV bulk JSON 文件。
 *
 * 用法：
 *   node scripts/export-migration.mjs /path/to/collections.json [/path/to/removed.json]
 */
import fs from 'node:fs';
import path from 'node:path';

const collectionsPath = process.argv[2];
const removedPath = process.argv[3];

if (!collectionsPath || !fs.existsSync(collectionsPath)) {
  console.error('Usage: node scripts/export-migration.mjs <collections.json> [removed.json]');
  process.exit(1);
}

const collections = JSON.parse(fs.readFileSync(collectionsPath, 'utf-8'));
const removed = removedPath && fs.existsSync(removedPath)
  ? JSON.parse(fs.readFileSync(removedPath, 'utf-8'))
  : [];

if (!Array.isArray(collections) || !Array.isArray(removed)) {
  console.error('collections.json and removed.json must be JSON arrays');
  process.exit(1);
}

const sqlEscape = (s) => s.replace(/'/g, "''");
const sqlLines = [
  'CREATE TABLE IF NOT EXISTS mk_kv (key TEXT PRIMARY KEY, value TEXT NOT NULL, expires_at INTEGER);',
  `INSERT INTO mk_kv (key, value, expires_at) VALUES ('mkplayer:collections', '${sqlEscape(JSON.stringify(collections))}', NULL) ON CONFLICT(key) DO UPDATE SET value = excluded.value, expires_at = NULL;`,
  `INSERT INTO mk_kv (key, value, expires_at) VALUES ('mkplayer:removed', '${sqlEscape(JSON.stringify(removed))}', NULL) ON CONFLICT(key) DO UPDATE SET value = excluded.value, expires_at = NULL;`,
];

const outSql = path.resolve('migration-d1.sql');
const outKv = path.resolve('migration-kv.json');

fs.writeFileSync(outSql, sqlLines.join('\n') + '\n', 'utf-8');
fs.writeFileSync(
  outKv,
  JSON.stringify(
    [
      { key: 'mkplayer:collections', value: JSON.stringify(collections) },
      { key: 'mkplayer:removed', value: JSON.stringify(removed) },
    ],
    null,
    2
  ) + '\n',
  'utf-8'
);

console.log(`Exported ${collections.length} collections and ${removed.length} removed items:`);
console.log(`  D1 SQL : ${outSql}`);
console.log(`  KV Bulk: ${outKv}`);

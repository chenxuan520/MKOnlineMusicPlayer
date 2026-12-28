#!/usr/bin/env node
/**
 * 将原 PHP 服务器的 collections/collections.json（与可选 removed.json）
 * 转换为 EdgeOne KV 导入文件（每个 Key 独立保存，可直接粘贴至 EdgeOne KV 控制台或通过脚本写入）。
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

const outPath = path.resolve('migration-edgeone-kv.json');
fs.writeFileSync(
  outPath,
  JSON.stringify(
    {
      'mkplayer:collections': JSON.stringify(collections),
      'mkplayer:removed': JSON.stringify(removed),
    },
    null,
    2
  ) + '\n',
  'utf-8'
);

console.log(`Exported ${collections.length} collections and ${removed.length} removed items to ${outPath}`);
console.log('Keys to write in EdgeOne KV namespace (variable name: MK_KV):');
console.log('  - mkplayer:collections');
console.log('  - mkplayer:removed');

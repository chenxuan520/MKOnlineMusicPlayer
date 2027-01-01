import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const cfRoot = path.resolve(__dirname, '..');
const repoRoot = path.resolve(cfRoot, '..');
const outDir = path.join(cfRoot, 'public');

const STATIC_ENTRIES = [
  'index.html',
  'favicon.ico',
  'css',
  'js',
  'images',
  'plugns/layui',
  'plugns/killie',
];

function copyRecursive(src, dest) {
  const stat = fs.statSync(src);
  if (stat.isDirectory()) {
    fs.mkdirSync(dest, { recursive: true });
    for (const entry of fs.readdirSync(src)) {
      if (entry.startsWith('.')) continue;
      copyRecursive(path.join(src, entry), path.join(dest, entry));
    }
    return;
  }
  // 严格禁止复制任何 PHP 源码、备份或敏感数据文件到静态目录
  const lower = src.toLowerCase();
  if (lower.endsWith('.php') || lower.endsWith('.bak')) return;
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.copyFileSync(src, dest);
}

fs.rmSync(outDir, { recursive: true, force: true });
fs.mkdirSync(outDir, { recursive: true });

let copied = 0;
for (const rel of STATIC_ENTRIES) {
  const src = path.join(repoRoot, rel);
  if (!fs.existsSync(src)) {
    console.warn(`[sync-assets] skip missing: ${rel}`);
    continue;
  }
  copyRecursive(src, path.join(outDir, rel));
  copied++;
}

// 若本地已编译最新 Android Debug APK（< 25 MiB），顺带同步为直链下载包（不入 Git）
const localApk = path.join(repoRoot, 'android/app/build/outputs/apk/debug/app-debug.apk');
if (fs.existsSync(localApk) && fs.statSync(localApk).size < 25 * 1024 * 1024) {
  fs.copyFileSync(localApk, path.join(outDir, 'MKOnlineMusicPlayer.apk'));
  copied++;
}

console.log(`[cloudflare] synced ${copied} static entries into ${outDir}`);

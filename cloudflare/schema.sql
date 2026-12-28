-- Cloudflare D1 表结构（运行时也会自动执行 CREATE TABLE IF NOT EXISTS 兜底）
CREATE TABLE IF NOT EXISTS mk_kv (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL,
  expires_at INTEGER
);

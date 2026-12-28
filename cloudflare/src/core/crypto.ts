/**
 * 纯 Web-Standard 加密与编码工具（零 Node 依赖，兼容 Cloudflare Workers / EdgeOne Edge Functions / Node 22）。
 * 包含：纯 JS MD5、网易云 picId 加密、WebCrypto AES-128-CBC、BigInt 1024-bit RSA (weapi)、恒定时间字符串比对。
 */

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder('utf-8');

const RSA_MODULUS = BigInt(
  '0x00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7'
);
const RSA_PUBKEY = 65537n;
const NETEASE_NONCE = '0CoJUm6Qyw8W8jud';
const NETEASE_IV = '0102030405060708';

// ---------- Base64 (纯标准实现，不依赖 Node Buffer) ----------

export function bytesToBase64(bytes: Uint8Array): string {
  let binary = '';
  const chunkSize = 0x8000;
  for (let i = 0; i < bytes.length; i += chunkSize) {
    const sub = bytes.subarray(i, i + chunkSize);
    binary += String.fromCharCode(...sub);
  }
  return btoa(binary);
}

export function base64ToUtf8(raw: string): string {
  const cleaned = raw.replace(/\s+/g, '');
  if (!cleaned) return '';
  try {
    const binary = atob(cleaned);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return textDecoder.decode(bytes);
  } catch {
    return '';
  }
}

// ---------- 纯 JS MD5 (RFC 1321) ----------

const MD5_S = [
  7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
  5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
  4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
  6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
];

const MD5_K = new Uint32Array(64);
for (let i = 0; i < 64; i++) {
  MD5_K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 0x100000000) >>> 0;
}

export function md5Bytes(input: Uint8Array): Uint8Array {
  const origLen = input.length;
  const bitLen = origLen * 8;
  const padLen = ((origLen + 8) % 64 === 0 ? 0 : 64 - ((origLen + 8) % 64));
  const totalLen = origLen + 1 + padLen + 8;
  // Recompute exact padding length: need (origLen + 1 + zeros) % 64 === 56
  const rem = (origLen + 1) % 64;
  const zeroPad = rem <= 56 ? 56 - rem : 120 - rem;
  const padded = new Uint8Array(origLen + 1 + zeroPad + 8);
  padded.set(input, 0);
  padded[origLen] = 0x80;
  const view = new DataView(padded.buffer);
  const lowBits = bitLen >>> 0;
  const highBits = Math.floor(bitLen / 0x100000000) >>> 0;
  view.setUint32(padded.length - 8, lowBits, true);
  view.setUint32(padded.length - 4, highBits, true);
  void totalLen;

  let a0 = 0x67452301;
  let b0 = 0xefcdab89;
  let c0 = 0x98badcfe;
  let d0 = 0x10325476;
  const M = new Uint32Array(16);

  for (let offset = 0; offset < padded.length; offset += 64) {
    for (let j = 0; j < 16; j++) {
      M[j] = view.getUint32(offset + j * 4, true);
    }
    let A = a0;
    let B = b0;
    let C = c0;
    let D = d0;
    for (let i = 0; i < 64; i++) {
      let F: number;
      let g: number;
      if (i < 16) {
        F = (B & C) | (~B & D);
        g = i;
      } else if (i < 32) {
        F = (D & B) | (~D & C);
        g = (5 * i + 1) % 16;
      } else if (i < 48) {
        F = B ^ C ^ D;
        g = (3 * i + 5) % 16;
      } else {
        F = C ^ (B | ~D);
        g = (7 * i) % 16;
      }
      const sum = (F + A + MD5_K[i] + M[g]) >>> 0;
      A = D;
      D = C;
      C = B;
      const s = MD5_S[i];
      B = (B + ((sum << s) | (sum >>> (32 - s)))) >>> 0;
    }
    a0 = (a0 + A) >>> 0;
    b0 = (b0 + B) >>> 0;
    c0 = (c0 + C) >>> 0;
    d0 = (d0 + D) >>> 0;
  }

  const out = new Uint8Array(16);
  const outView = new DataView(out.buffer);
  outView.setUint32(0, a0, true);
  outView.setUint32(4, b0, true);
  outView.setUint32(8, c0, true);
  outView.setUint32(12, d0, true);
  return out;
}

export function md5Hex(input: string): string {
  const digest = md5Bytes(textEncoder.encode(input));
  let hex = '';
  for (let i = 0; i < digest.length; i++) {
    hex += digest[i].toString(16).padStart(2, '0');
  }
  return hex;
}

/** 网易云封面 picId 加密（与 Meting.php / DirectMeting.kt 完全一致）。 */
export function neteaseEncryptId(id: string): string {
  const magic = '3go8&$8*3*3h0k(2)2';
  const bytes = new Uint8Array(id.length);
  for (let i = 0; i < id.length; i++) {
    bytes[i] = (id.charCodeAt(i) & 0xff) ^ (magic.charCodeAt(i % magic.length) & 0xff);
  }
  const digest = md5Bytes(bytes);
  return bytesToBase64(digest).replace(/\//g, '_').replace(/\+/g, '-');
}

// ---------- 网易云 weapi (双重 AES-128-CBC + 1024-bit RSA) ----------

function modPow(base: bigint, exp: bigint, mod: bigint): bigint {
  let result = 1n;
  let b = base % mod;
  let e = exp;
  while (e > 0n) {
    if ((e & 1n) === 1n) {
      result = (result * b) % mod;
    }
    e >>= 1n;
    b = (b * b) % mod;
  }
  return result;
}

function bytesToBigInt(bytes: Uint8Array): bigint {
  let hex = '';
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, '0');
  }
  return hex ? BigInt('0x' + hex) : 0n;
}

async function aesCbcBase64(data: Uint8Array, keyAscii: string, ivAscii: string): Promise<string> {
  const keyBytes = new Uint8Array(textEncoder.encode(keyAscii));
  const ivBytes = new Uint8Array(textEncoder.encode(ivAscii));
  const plainBytes = new Uint8Array(data);
  const cryptoKey = await crypto.subtle.importKey('raw', keyBytes, { name: 'AES-CBC' }, false, ['encrypt']);
  const encrypted = await crypto.subtle.encrypt({ name: 'AES-CBC', iv: ivBytes }, cryptoKey, plainBytes);
  return bytesToBase64(new Uint8Array(encrypted));
}

function randomHex16(): string {
  const bytes = new Uint8Array(8);
  crypto.getRandomValues(bytes);
  let out = '';
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, '0');
  }
  return out;
}

export async function encryptNeteaseWeapi(payload: Record<string, unknown>): Promise<{ params: string; encSecKey: string }> {
  const skey = randomHex16();
  const rawBytes = textEncoder.encode(JSON.stringify(payload));
  const first = await aesCbcBase64(rawBytes, NETEASE_NONCE, NETEASE_IV);
  const params = await aesCbcBase64(textEncoder.encode(first), skey, NETEASE_IV);

  const reversedKey = skey.split('').reverse().join('');
  const revBytes = textEncoder.encode(reversedKey);
  const encSecKey = modPow(bytesToBigInt(revBytes), RSA_PUBKEY, RSA_MODULUS)
    .toString(16)
    .padStart(256, '0');

  return { params, encSecKey };
}

/** 恒定时间字符串比对（防止密码接口时序侧信道）。 */
export function timingSafeEqual(a: string, b: string): boolean {
  const ba = textEncoder.encode(a);
  const bb = textEncoder.encode(b);
  const maxLen = Math.max(ba.length, bb.length);
  let diff = ba.length ^ bb.length;
  for (let i = 0; i < maxLen; i++) {
    diff |= (ba[i] ?? 0) ^ (bb[i] ?? 0);
  }
  return diff === 0;
}

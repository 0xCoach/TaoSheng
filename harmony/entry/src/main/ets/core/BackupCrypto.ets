/**
 * 备份包口令加密 —— 对齐原版 backup/BackupEncryption.kt。
 *
 * 口径（照原版，不自创）：
 * 1. 魔数头：`RESOUND-ENC-1\n`（ASCII）+ 16 字节随机盐 + 12 字节随机 nonce；头部整体作为 AAD。
 * 2. KDF：PBKDF2WithHmacSHA256，210,000 迭代，派生 256bit（32 字节）密钥；盐取头部 16B。
 * 3. 对称：AES/GCM/NoPadding，128bit tag；nonce 取头部 12B。密文末尾 16B 为 GCM tag。
 * 4. 上限 2GB；口令错误 / 篡改导致 AEAD 校验失败 → 抛「口令不对」。
 * 5. 明文包：无魔数头，isEncrypted=false，走原有明文 zip 链路，保持兼容。
 *
 * 与原版的差异（如实记录）：
 * - 鸿蒙 PBKDF2 password 直接以 UTF-8 字符串进 KDF（原版 PBEKeySpec 用 char[]）；本模块只在鸿蒙内自加密
 *   自解密，不与 Android 包互操作，口径自洽即可。
 * - 口令在偏好里的包裹存储（原版 Android Keystore）本轮未做，见遗留加固项；默认不设口令即明文。
 */
import { fileIo } from '@kit.CoreFileKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { util } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';

export const BACKUP_PASS_ERR: string = '口令不对';
const PASS_EMPTY: string = '这份备份加了密，请输入口令';
const TOO_BIG: string = '备份文件过大';
const BAD_FORMAT: string = '加密备份格式不支持或已损坏';

const ITERATIONS: number = 210_000;
const KEY_SIZE: number = 32;
const SALT_LEN: number = 16;
const NONCE_LEN: number = 12;
const TAG_LEN: number = 16;
const MAX_BYTES: number = 2 * 1024 * 1024 * 1024;

function magicBytes(): Uint8Array {
  return util.TextEncoder.create('utf-8').encodeInto('RESOUND-ENC-1\n');
}

function concat(parts: Uint8Array[]): Uint8Array {
  let total: number = 0;
  for (let i = 0; i < parts.length; i++) {
    total += parts[i].length;
  }
  const out: Uint8Array = new Uint8Array(total);
  let off: number = 0;
  for (let i = 0; i < parts.length; i++) {
    out.set(parts[i], off);
    off += parts[i].length;
  }
  return out;
}

function readAll(path: string): Uint8Array {
  const st = fileIo.statSync(path);
  if (st.size > MAX_BYTES) {
    throw new Error(TOO_BIG);
  }
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return new Uint8Array(buf);
}

function writeAll(path: string, data: Uint8Array): void {
  const f: fileIo.File = fileIo.openSync(path,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength));
  fileIo.closeSync(f);
}

function deriveKey(passphrase: string, salt: Uint8Array): cryptoFramework.SymKey {
  const kdf: cryptoFramework.Kdf = cryptoFramework.createKdf('PBKDF2|SHA256');
  const spec: cryptoFramework.PBKDF2Spec = {
    algName: 'PBKDF2',
    password: passphrase,
    salt: salt,
    iterations: ITERATIONS,
    keySize: KEY_SIZE,
  };
  const secret: cryptoFramework.DataBlob = kdf.generateSecretSync(spec);
  const gen: cryptoFramework.SymKeyGenerator = cryptoFramework.createSymKeyGenerator('AES256');
  return gen.convertKeySync({ data: secret.data });
}

function encryptBytes(plain: Uint8Array, passphrase: string): Uint8Array {
  const magic: Uint8Array = magicBytes();
  const rnd: cryptoFramework.Random = cryptoFramework.createRandom();
  const salt: Uint8Array = rnd.generateRandomSync(SALT_LEN).data;
  const nonce: Uint8Array = rnd.generateRandomSync(NONCE_LEN).data;
  const header: Uint8Array = concat([magic, salt, nonce]);

  const key: cryptoFramework.SymKey = deriveKey(passphrase, salt);
  const gcm: cryptoFramework.GcmParamsSpec = {
    algName: 'GcmParamsSpec',
    iv: { data: nonce },
    aad: { data: header },
    authTag: { data: new Uint8Array(16) },
  };
  const cipher: cryptoFramework.Cipher = cryptoFramework.createCipher('AES256|GCM');
  cipher.initSync(cryptoFramework.CryptoMode.ENCRYPT_MODE, key, gcm);
  const parts: Uint8Array[] = [];
  const upd: cryptoFramework.DataBlob | null = cipher.updateSync({ data: plain });
  if (upd !== null && upd !== undefined && upd.data !== null) {
    parts.push(upd.data);
  }
  const fin: cryptoFramework.DataBlob | null = cipher.doFinalSync(null);
  if (fin !== null && fin !== undefined && fin.data !== null) {
    parts.push(fin.data);
  }
  const merged: Uint8Array = concat(parts);
  if (merged.length < TAG_LEN) {
    throw new Error(BAD_FORMAT);
  }
  const ct: Uint8Array = merged.slice(0, merged.length - TAG_LEN);
  const tag: Uint8Array = merged.slice(merged.length - TAG_LEN);
  return concat([header, ct, tag]);
}

function decryptBytes(data: Uint8Array, passphrase: string): Uint8Array {
  const magic: Uint8Array = magicBytes();
  const headerLen: number = magic.length + SALT_LEN + NONCE_LEN;
  if (data.length < headerLen + TAG_LEN) {
    throw new Error(BAD_FORMAT);
  }
  for (let i = 0; i < magic.length; i++) {
    if (data[i] !== magic[i]) {
      throw new Error(BAD_FORMAT);
    }
  }
  const salt: Uint8Array = data.slice(magic.length, magic.length + SALT_LEN);
  const nonce: Uint8Array = data.slice(magic.length + SALT_LEN, headerLen);
  const header: Uint8Array = data.slice(0, headerLen);
  const tag: Uint8Array = data.slice(data.length - TAG_LEN);
  const ct: Uint8Array = data.slice(headerLen, data.length - TAG_LEN);

  const key: cryptoFramework.SymKey = deriveKey(passphrase, salt);
  const gcm: cryptoFramework.GcmParamsSpec = {
    algName: 'GcmParamsSpec',
    iv: { data: nonce },
    aad: { data: header },
    authTag: { data: tag },
  };
  const cipher: cryptoFramework.Cipher = cryptoFramework.createCipher('AES256|GCM');
  cipher.initSync(cryptoFramework.CryptoMode.DECRYPT_MODE, key, gcm);
  const parts: Uint8Array[] = [];
  const upd: cryptoFramework.DataBlob | null = cipher.updateSync({ data: ct });
  if (upd !== null && upd !== undefined && upd.data !== null) {
    parts.push(upd.data);
  }
  const fin: cryptoFramework.DataBlob | null = cipher.doFinalSync(null);
  if (fin !== null && fin !== undefined && fin.data !== null) {
    parts.push(fin.data);
  }
  return concat(parts);
}

/** 判定一个包是不是加密包（读前魔数字节）。 */
export class BackupCrypto {
  static isEncrypted(path: string): boolean {
    try {
      if (!fileIo.accessSync(path)) {
        return false;
      }
      const magic: Uint8Array = magicBytes();
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const buf: ArrayBuffer = new ArrayBuffer(magic.length);
      const n: number = fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      if (n !== magic.length) {
        return false;
      }
      const head: Uint8Array = new Uint8Array(buf);
      for (let i = 0; i < magic.length; i++) {
        if (head[i] !== magic[i]) {
          return false;
        }
      }
      return true;
    } catch (e) {
      return false;
    }
  }

  /** 加密：src 明文 zip → dst 加密包。 */
  static encryptFile(src: string, dst: string, passphrase: string): void {
    const plain: Uint8Array = readAll(src);
    const out: Uint8Array = encryptBytes(plain, passphrase);
    writeAll(dst, out);
  }

  /** 用指定口令解密：src 加密包 → dst 明文 zip；口令错误抛「口令不对」。 */
  static decryptFile(src: string, dst: string, passphrase: string): void {
    const data: Uint8Array = readAll(src);
    const plain: Uint8Array = decryptBytes(data, passphrase);
    writeAll(dst, plain);
  }

  /**
   * 候选口令逐个试（存储口令 + 本次输入，去空去重）；全失败抛「口令不对」。
   * 与原版 decrypt(stored, supplied) 同口径。
   */
  static decryptAny(src: string, dst: string, stored: string, supplied: string): void {
    const candidates: string[] = [];
    const push = (v: string): void => {
      const t: string = v === undefined || v === null ? '' : `${v}`.trim();
      if (t !== '' && candidates.indexOf(t) < 0) {
        candidates.push(t);
      }
    };
    push(stored);
    push(supplied);
    if (candidates.length === 0) {
      throw new Error(PASS_EMPTY);
    }
    let lastErr: string = BACKUP_PASS_ERR;
    for (let i = 0; i < candidates.length; i++) {
      try {
        BackupCrypto.decryptFile(src, dst, candidates[i]);
        return;
      } catch (e) {
        const err = e as BusinessError;
        lastErr = `${err.code}:${err.message}`;
        // 口令不对 / AEAD 失败继续试下一个；格式损坏之类直接抛出
        if (`${err.message}`.indexOf(BAD_FORMAT) >= 0 || `${err.message}`.indexOf(TOO_BIG) >= 0) {
          throw new Error(lastErr);
        }
      }
    }
    throw new Error(BACKUP_PASS_ERR);
  }
}

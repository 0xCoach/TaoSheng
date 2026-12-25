/**
 * 沙箱证据的 hilog 旁路（#160 / #102 取证）。
 *
 * 边界事实：真机私有目录（filesDir / el1 / el2）对 hdc shell 的 uid=2000 一律
 * Permission denied，无 run-as，也读不到 /proc/<pid>/cwd；命令行直拉沙箱文件走不通。
 * 关键小文件在落盘的同时按固定分块回放 hilog，电脑侧 hdc 按标记顺序拼接即可还原，
 * 全程不需要在手机上点分享、再把文件转发回电脑。
 *
 * 先例：B12 CSV 按块回放（NonStreamingAsrWithVadWorker.b12ExportCsv）。
 */
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Runtime } from './Runtime';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

/** 单块字符上限：沿用 B12 的 700，避开 hilog 单条长度上限。 */
const CHUNK: number = 700;

function log(k: string, v: string): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, v);
}

/** 控制字符转义成字面量：CRLF 会被 hilog 当成真实换行，把一条 chunk 切成多行、续行丢键。 */
function escapeControl(s: string): string {
  return s.replace(/\r/g, '\\r').replace(/\n/g, '\\n').replace(/\t/g, '\\t');
}

/**
 * 把一段文本按 700 字符分块回放：`<marker>_chunk_1..N`，末尾两条
 * `<marker>_chunks`（块数）、`<marker>_chars`（总字符数）。
 * 电脑侧按 chunk 序号拼接、再把字面 `\r`/`\n`/`\t` 还原即得原文；空文本不打任何块。
 * 调用方必须保证文本里不含授权码等凭据（只回放邮件正文 MIME、重认进度这类旁路数据）。
 */
export function dumpChunked(marker: string, text: string | undefined): void {
  // 证据回放只用于本地调试；公开发布默认关闭，避免正文 / 诊断包被写进系统日志。
  if (!Runtime.allowDebugHooks || text === undefined || text === '') {
    return;
  }
  const n: number = Math.ceil(text.length / CHUNK);
  for (let i = 0; i < n; i++) {
    log(`${marker}_chunk_${i + 1}`, escapeControl(text.substring(i * CHUNK, (i + 1) * CHUNK)));
  }
  log(`${marker}_chunks`, `${n}`);
  log(`${marker}_chars`, `${text.length}`);
}

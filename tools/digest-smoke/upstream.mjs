// 只放行本轮指定模型与北京工作空间。日志只含开关、用量与响应状态。
import { appendFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
const send = globalThis.fetch;
globalThis.fetch = async (url, options) => {
  const end = new URL(url);
  const payload = JSON.parse(options.body);
  const thinking = process.env.DIGEST_GROUP !== 'C';
  const model = process.env.DIGEST_GROUP === 'A' ? 'qwen-flash' : 'qwen3.7-flash';
  if (end.href !== process.env.DIGEST_ENDPOINT || end.protocol !== 'https:' ||
      payload.model !== model || payload.enable_thinking !== thinking ||
      payload.stream !== false || options.redirect !== 'manual') {
    throw Error('实测请求与分组或目的地不符');
  }
  const response = await send(url, options);
  const result = await response.clone().json().catch(() => ({}));
  const message = result.choices?.[0]?.message;
  appendFileSync(process.env.DIGEST_AUDIT, JSON.stringify({
    model, thinking, status: response.status, usage: result.usage ?? null,
    servedModel: result.model, reasoning: Boolean(message?.reasoning_content),
    inputHash: createHash('sha256').update(payload.messages.map(m => m.content).join('\0')).digest('hex'),
    content: message?.content,
    finish: result.choices?.[0]?.finish_reason,
  }) + '\n');
  return response;
};

// 在本机临时服务内核对实际出站请求，只保留核验需要的字段。
import { appendFileSync } from "node:fs";

const send = globalThis.fetch;
globalThis.fetch = async (url, options) => {
  const endpoint = String(url);
  if (endpoint !== process.env.SMOKE_CHAT_ENDPOINT) throw new Error("评测请求地址不符");
  const body = JSON.parse(options.body);
  if (body.model !== process.env.SMOKE_CHAT_MODEL || body.enable_thinking !== false) {
    throw new Error("评测请求模型或思考开关不符");
  }
  appendFileSync(process.env.SMOKE_ROUTE_LOG, JSON.stringify({
    model: body.model, thinking: body.enable_thinking, host: new URL(endpoint).hostname,
  }) + "\n");
  return send(url, { ...options, redirect: "error" });
};

/**
 * 规范形式的序列化与 queryHash。
 *
 * `query_hash` **只覆盖语义段**（model / select / where / orderBy / page）。
 * `context` 与 `options` 不参与指纹 —— 它们不改变结果，所以「同一查询换个
 * purpose 提交」应当命中同一份缓存。见 docs/data-model.md。
 */

import type { Page, Query, QueryOptions, RequestContext } from './types';

const SEMANTIC_KEYS = ['model', 'select', 'where', 'orderBy', 'page'] as const;

/** 键序稳定的 JSON —— 同一语义查询必须序列化成同一串字节。 */
export function canonicalJson(value: unknown): string {
  return JSON.stringify(sortKeys(value));
}

function sortKeys(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(sortKeys);
  if (value === null || typeof value !== 'object') return value;
  const src = value as Record<string, unknown>;
  const out: Record<string, unknown> = {};
  for (const key of Object.keys(src).sort()) {
    if (src[key] === undefined) continue;
    out[key] = sortKeys(src[key]);
  }
  return out;
}

/** 摘掉执行段与身份段，只留语义段。 */
export function semanticSegment(query: Query): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const key of SEMANTIC_KEYS) {
    const v = query[key];
    if (v !== undefined) out[key] = v;
  }
  return out;
}

/**
 * `sha256:` + 前 16 位十六进制。mock 用它做出「紧凑 → 规范」的哈希相等证据：
 * 两边真的各算一次，不是复制过去的。
 */
export async function queryHash(query: Query): Promise<string> {
  const bytes = new TextEncoder().encode(canonicalJson(semanticSegment(query)));
  const subtle = globalThis.crypto?.subtle;
  if (subtle) {
    const digest = await subtle.digest('SHA-256', bytes);
    const hex = Array.from(new Uint8Array(digest))
      .map((b) => b.toString(16).padStart(2, '0'))
      .join('');
    return `sha256:${hex.slice(0, 16)}`;
  }
  return `sha256:${fnv1a64(bytes)}`;
}

/** 非安全上下文（无 crypto.subtle）下的退化实现，仅用于 mock 展示。 */
function fnv1a64(bytes: Uint8Array): string {
  let hash = 0xcbf29ce484222325n;
  const prime = 0x100000001b3n;
  const mask = 0xffffffffffffffffn;
  for (const b of bytes) {
    hash = ((hash ^ BigInt(b)) * prime) & mask;
  }
  return hash.toString(16).padStart(16, '0');
}

/** 去掉空串 / 空对象，让请求体如实反映「用户没填」而不是「填了空」。 */
export function pruneForWire(query: Query): Query {
  const out: Query = { model: query.model, select: query.select };
  if (query.where) out.where = query.where;
  if (query.orderBy && query.orderBy.length > 0) out.orderBy = query.orderBy;

  if (query.page) {
    const page: Page = {};
    if (typeof query.page.limit === 'number') page.limit = query.page.limit;
    if (query.page.cursor) page.cursor = query.page.cursor;
    if (Object.keys(page).length > 0) out.page = page;
  }

  if (query.context) {
    const ctx: RequestContext = {};
    for (const key of ['tenant', 'actor', 'purpose'] as const) {
      const v = query.context[key];
      if (v && v.trim() !== '') ctx[key] = v;
    }
    if (Object.keys(ctx).length > 0) out.context = ctx;
  }

  if (query.options) {
    const opts: QueryOptions = {};
    for (const key of ['waitMs', 'timeoutMs', 'maxBytesScanned'] as const) {
      const v = query.options[key];
      if (typeof v === 'number') opts[key] = v;
    }
    const hints = query.options.hints;
    if (hints && Object.keys(hints).length > 0) opts.hints = hints;
    if (Object.keys(opts).length > 0) out.options = opts;
  }

  return out;
}

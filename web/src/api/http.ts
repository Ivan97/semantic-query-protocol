/** 真实后端。`/api` 由 Vite dev server 代理到 dev.sqp.http.ConsoleServer。 */

import { pruneForWire } from '../protocol/canonical';
import type { DialectName, ModelSpec, Query } from '../protocol/types';
import { ApiError } from './types';
import type {
  AstResponse,
  CompactResponse,
  EnginesResponse,
  ExplainResponse,
  FieldValuesResponse,
  HealthResponse,
  ModelsResponse,
  QueryResponse,
  SqpApi,
  ValidateResponse,
} from './types';

const BASE = '/api';

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`${BASE}${path}`, {
    ...init,
    headers: { 'content-type': 'application/json; charset=utf-8', ...init?.headers },
  });

  const text = await response.text();
  let body: unknown = null;
  if (text) {
    try {
      body = JSON.parse(text);
    } catch {
      throw new ApiError(response.status, 'MALFORMED_RESPONSE', text.slice(0, 200));
    }
  }

  // 校验失败是 200 —— 失败在 body 的 valid/violations 里，不在状态码里。
  if (!response.ok) {
    const envelope = body as { error?: { code?: string; message?: string } } | null;
    throw new ApiError(
      response.status,
      envelope?.error?.code ?? `HTTP_${response.status}`,
      envelope?.error?.message ?? response.statusText,
    );
  }
  return body as T;
}

function post<T>(path: string, payload: unknown): Promise<T> {
  return request<T>(path, { method: 'POST', body: JSON.stringify(payload) });
}

export const httpApi: SqpApi = {
  health: () => request<HealthResponse>('/health'),
  models: () => request<ModelsResponse>('/models'),
  model: (name, dialect) =>
    request<ModelSpec>(`/models/${encodeURIComponent(name)}?dialect=${dialect}`),

  validate: (query: Query) => post<ValidateResponse>('/validate', { query: pruneForWire(query) }),

  ast: (query: Query, dialect: DialectName) =>
    post<AstResponse>('/ast', { query: pruneForWire(query), dialect }),

  explain: (query: Query, dialect: DialectName) =>
    post<ExplainResponse>('/explain', { query: pruneForWire(query), dialect }),

  runQuery: (query: Query, dialect: DialectName) =>
    post<QueryResponse>('/query', {
      query: pruneForWire(query),
      dialect,
      idempotencyKey: null,
    }),

  fieldValues: (
    model: string,
    field: string,
    prefix: string,
    context?: { actor?: string; tenant?: string },
  ) => {
    // URLSearchParams 自己会做 percent-encode —— 服务端用的是 JDK 内置
    // HttpServer，原始 UTF-8 会让它抛 URISyntaxException 返回 400
    const search = new URLSearchParams({ prefix, limit: '50' });
    if (context?.actor) search.set('actor', context.actor);
    if (context?.tenant) search.set('tenant', context.tenant);
    return request<FieldValuesResponse>(
      `/models/${encodeURIComponent(model)}/fields/${encodeURIComponent(field)}/values?${search}`,
    );
  },

  compact: (model: string, queryString: string) =>
    post<CompactResponse>('/compact', { model, queryString }),

  engines: () => request<EnginesResponse>('/engines'),
};

export type { ModelSpec };

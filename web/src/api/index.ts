/**
 * 数据源选择。
 *
 * `VITE_ENABLE_MOCK=0` 时下面的 dynamic import 是死代码，
 * 整个 `mock/` chunk 不会出现在产物里 —— mock 逻辑不进生产代码路径。
 */

import { httpApi } from './http';
import type { SqpApi } from './types';

export const MOCK_AVAILABLE = import.meta.env.VITE_ENABLE_MOCK !== '0';

export const DataSource = { MOCK: 'mock', BACKEND: 'backend' } as const;
export type DataSource = (typeof DataSource)[keyof typeof DataSource];

export function defaultDataSource(): DataSource {
  if (!MOCK_AVAILABLE) return DataSource.BACKEND;
  return import.meta.env.VITE_USE_MOCK === '0' ? DataSource.BACKEND : DataSource.MOCK;
}

let mockPromise: Promise<SqpApi> | null = null;

async function loadMock(): Promise<SqpApi> {
  if (!MOCK_AVAILABLE) return httpApi;
  mockPromise ??= import('./mock').then((m) => m.mockApi);
  return mockPromise;
}

/** 拿到当前数据源的实现。mock 是异步加载的，所以这里统一返回 Promise。 */
export function resolveApi(source: DataSource): Promise<SqpApi> {
  return source === DataSource.MOCK ? loadMock() : Promise.resolve(httpApi);
}

export type { SqpApi } from './types';

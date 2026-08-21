import { useState } from 'react';

import type { QueryResponse } from '../../api/types';
import { ApiError, QueryStatus } from '../../api/types';
import { useApp } from '../../state/AppContext';
import { Badge, Empty, Section } from '../common/ui';
import { IncompleteNotice } from './AstPanel';

const NUMERIC_TYPES = new Set(['int', 'decimal']);

/**
 * 截断原因不能压成一个布尔 —— 两种截断的处置完全不同。
 * 撞上策略上限时后端**不给游标**：那不是分页走到了下一页，
 * 给个游标会诱导调用方接着翻，好像还能翻出剩下的来。
 */
const TruncationKind = {
  REQUEST: 'requestLimit',
  POLICY: 'policyLimit',
  UNKNOWN: 'unknown',
} as const;
type TruncationKind = (typeof TruncationKind)[keyof typeof TruncationKind];

const TRUNCATION_HINT: Record<TruncationKind, string> = {
  requestLimit:
    '结果被请求自己设的 limit 截断了 —— 还有下一页，把 nextCursor 塞回 page.cursor 继续翻。',
  policyLimit:
    '结果被模型声明的 limits.maxSize 削掉了，**不会给游标** —— 那不是分页走到了下一页，' +
    '翻不出剩下的。要看更多就收窄条件，或者改模型的上限。',
  unknown: '结果被截断了，但后端没说是被谁截的。',
};

function normalizeTruncatedBy(value: string | null | undefined): TruncationKind {
  const text = String(value ?? '').toLowerCase().replace(/_/g, '');
  if (text === 'requestlimit') return TruncationKind.REQUEST;
  if (text === 'policylimit') return TruncationKind.POLICY;
  return TruncationKind.UNKNOWN;
}

/**
 * 结果表格。
 *
 * 响应是**列式**的：`schema[i]` / `columns[i]` / 请求的 `select[i]` 按下标对齐，
 * 是同一个对应关系。转置在前端做 —— 行式结构会把列名按「行数 × 列数」重复传输，
 * 宽结果集下体积差 3–10 倍。
 */
export function ResultPanel() {
  const { api, state, dispatch, health, violations, incomplete } = useApp();
  const [result, setResult] = useState<QueryResponse | null>(null);
  const [running, setRunning] = useState(false);
  const [error, setError] = useState<{ code: string; message: string } | null>(null);

  const model = state.model;
  const dbDown = health?.mysql === false;
  const blockedReason = !model
    ? '先选一个模型'
    : state.query.select.length === 0
      ? 'select 不得为空'
      : incomplete.length > 0
        ? '表单未完成'
        : violations.length > 0
          ? '校验未通过，执行按钮保持禁用'
          : !model.executable
            ? '该模型没有对应的物理表，只能校验与预览 SQL'
            : dbDown
              ? '数据库连不上 —— 跑 docker compose -f docker/compose.yaml up -d'
              : null;

  const run = () => {
    if (!api || !model) return;
    setRunning(true);
    setError(null);
    setResult(null);
    api
      .runQuery(state.query, state.dialect)
      .then(setResult)
      .catch((e: unknown) =>
        setError(
          e instanceof ApiError
            ? { code: e.code, message: e.message }
            : { code: 'REQUEST_FAILED', message: e instanceof Error ? e.message : String(e) },
        ),
      )
      .finally(() => setRunning(false));
  };

  if (incomplete.length > 0) return <IncompleteNotice count={incomplete.length} />;

  const nextCursor = result?.stats.nextCursor;

  return (
    <div className="column-scroll">
      <div className="row wrap" style={{ marginBottom: 8 }}>
        <button type="button" className="primary" disabled={!!blockedReason || running} onClick={run}>
          {running ? '执行中…' : '运行'}
        </button>
        {nextCursor ? (
          <button
            type="button"
            title="把 nextCursor 塞回 page.cursor 就是翻页 —— 游标是引擎自定义的黑盒，协议只承诺原样传回"
            onClick={() =>
              dispatch({
                type: 'setPage',
                page: { ...state.query.page, cursor: nextCursor },
              })
            }
          >
            下一页 →
          </button>
        ) : null}
        {state.query.page?.cursor ? (
          <button
            type="button"
            onClick={() => {
              const page = { ...state.query.page };
              delete page.cursor;
              dispatch({ type: 'setPage', page });
            }}
          >
            回到首页
          </button>
        ) : null}
        {blockedReason ? <span className="tiny">{blockedReason}</span> : null}
      </div>

      {dbDown ? (
        <div className="verdict warn">
          <code>mysql:false</code> —— 容器没起来。校验 / SQL 预览 / AST 仍然可用，它们不需要数据库。
        </div>
      ) : null}

      {error ? (
        <div className="verdict bad">
          <span className="mono">{error.code}</span> {error.message}
          {error.code === 'MODEL_NOT_EXECUTABLE' ? (
            <div className="tiny" style={{ marginTop: 3 }}>
              这是 <strong>503</strong>，不是一个失败的查询响应 —— 环境问题不是查询的问题。
              校验、SQL 预览、AST 仍然可用。
            </div>
          ) : null}
        </div>
      ) : null}
      {!result ? <Empty>还没有执行过。</Empty> : <ResultBody result={result} />}
    </div>
  );
}

function ResultBody({ result }: { result: QueryResponse }) {
  const failed = result.status === QueryStatus.FAILED;
  const rowCount = result.columns[0]?.values.length ?? 0;

  return (
    <>
      <div className={`verdict ${failed ? 'bad' : 'ok'}`}>
        <span className="row wrap">
          <Badge tone={failed ? 'unsupported' : 'native'}>{result.status}</Badge>
          <span className="mono">{result.queryId}</span>
          <span className="tiny">
            {result.stats.rowCount} 行 · {result.stats.elapsedMs} ms
          </span>
          {result.stats.truncated ? (
            <Badge tone="emulated" title={TRUNCATION_HINT[normalizeTruncatedBy(result.stats.truncatedBy)]}>
              truncated · {result.stats.truncatedBy ?? '?'}
            </Badge>
          ) : null}
          {result.stats.nextCursor ? <Badge tone="dim">有下一页</Badge> : null}
        </span>
      </div>

      {result.stats.truncated ? (
        <div className="verdict warn">
          {TRUNCATION_HINT[normalizeTruncatedBy(result.stats.truncatedBy)]}
        </div>
      ) : null}

      {result.error ? (
        <div className="violation-item">
          <span className="mono" style={{ color: 'var(--error)' }}>
            {result.error.code}
          </span>
          <div>{result.error.message}</div>
          {result.error.target ? <div className="tiny mono">target: {result.error.target}</div> : null}
        </div>
      ) : null}

      {result.warnings.map((w, i) => (
        <div className="violation-item warn" key={i}>
          <span className="mono" style={{ color: 'var(--warn)' }}>
            {w.code}
          </span>
          <div>{w.message}</div>
        </div>
      ))}

      {result.schema.length > 0 ? (
        <Section title={`结果 · ${rowCount} 行 × ${result.schema.length} 列`}>
          <div style={{ overflowX: 'auto' }}>
            <table className="grid">
              <thead>
                <tr>
                  {result.schema.map((column, i) => (
                    <th key={i}>
                      <div>{column.name}</div>
                      <div className="tiny">
                        {column.kind} · {column.type}
                        {column.unit ? ` · ${column.unit}` : ''}
                      </div>
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {Array.from({ length: rowCount }, (_, row) => (
                  <tr key={row}>
                    {result.schema.map((column, col) => {
                      const source = result.columns[col];
                      const isNull = source?.nulls[row] === true;
                      const value = source?.values[row] ?? '';
                      return (
                        <td
                          key={col}
                          className={[
                            isNull ? 'null-cell' : '',
                            NUMERIC_TYPES.has(column.type) ? 'numeric' : '',
                          ]
                            .filter(Boolean)
                            .join(' ')}
                          title={isNull ? 'nulls[i] = true —— 与空字符串不是一回事' : undefined}
                        >
                          {/* null 与空字符串必须能区分：前者画成 ∅，后者是一个真的空格子 */}
                          {isNull ? '∅ null' : value}
                        </td>
                      );
                    })}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="tiny" style={{ marginTop: 5 }}>
            值统一以字符串承载，类型看 <code>schema[i].type</code>。decimal 用字符串同理：
            避免在传输层引入 double 精度问题。
          </div>
        </Section>
      ) : null}
    </>
  );
}

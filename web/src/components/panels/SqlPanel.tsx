import { useMemo, useState } from 'react';

import type { AstResponse, ExplainResponse, SqlPlan } from '../../api/types';
import { canonicalJson, pruneForWire } from '../../protocol/canonical';
import { DialectName } from '../../protocol/types';
import { HighlightedSql } from '../../sql/highlight';
import { useApp } from '../../state/AppContext';
import { useEndpoint } from '../../state/useEndpoint';
import { Empty, Section } from '../common/ui';
import { IncompleteNotice } from './AstPanel';
import { AstTree, injectedLabels } from './AstTree';

const DIALECTS: DialectName[] = [DialectName.MYSQL, DialectName.MAXCOMPUTE];

interface Bundle {
  explains: ExplainResponse[];
  /** 请求原样的 AST，用来和 hardenedAst 对比出被注入的节点。 */
  requestAst: AstResponse;
}

/**
 * SQL 预览。三件事必须如实呈现：
 *   1. SQL 是从 `hardenedAst` 对应的查询生成的，不是请求原样 ——
 *      行级安全谓词已经 AND 进去了
 *   2. 每个字面量都是 `?`，值单独列表展示，**不拼回 SQL 文本**
 *   3. 校验不过就没有 SQL —— 不存在「先生成再检查」的顺序
 */
export function SqlPanel() {
  const { api, state, incomplete } = useApp();
  const [compare, setCompare] = useState(false);
  const query = state.query;
  const runnable = Boolean(
    api && state.model && query.select.length > 0 && incomplete.length === 0,
  );
  const key = useMemo(
    () => `${canonicalJson(pruneForWire(query))}|${state.dialect}|${compare}`,
    [query, state.dialect, compare],
  );

  const dialects = compare ? DIALECTS : [state.dialect];
  const { data, error, loading } = useEndpoint<Bundle>(
    runnable && api
      ? async () => ({
          explains: await Promise.all(dialects.map((d) => api.explain(query, d))),
          requestAst: await api.ast(query, state.dialect),
        })
      : null,
    key,
  );

  if (incomplete.length > 0) return <IncompleteNotice count={incomplete.length} />;
  if (!runnable) {
    return (
      <div className="column-scroll">
        <Empty>先选模型并加至少一列。</Empty>
      </div>
    );
  }

  const first = data?.explains[0];

  return (
    <div className="column-scroll">
      <div className="row wrap" style={{ marginBottom: 8 }}>
        <label className="tiny row">
          <input type="checkbox" checked={compare} onChange={(e) => setCompare(e.target.checked)} />
          并排对比两个方言
        </label>
        {loading ? <span className="tiny">生成中…</span> : null}
      </div>

      {error ? <div className="verdict bad">{error}</div> : null}

      {first && !first.valid ? (
        <div className="verdict bad">
          校验不过就没有 SQL：<code>sql: null</code>。{first.violations.length} 条违规见「校验」页。
          不存在「先生成再检查」的顺序。
        </div>
      ) : null}

      {first?.valid ? (
        <div className={`verdict ${first.rowFilterApplied ? 'warn' : 'ok'}`}>
          {first.rowFilterApplied
            ? '行级安全谓词已注入 —— 下面的 SQL 是从 hardenedAst 生成的，不是请求原样。漏配的是模型，不是调用点。'
            : '该查询没有触发行级安全谓词。'}
        </div>
      ) : null}

      {data?.explains.map((response, i) => (
        <DialectBlock key={dialects[i]} dialect={dialects[i] ?? state.dialect} plan={response.sql} />
      ))}

      {first?.hardenedAst ? (
        <Section title="hardenedAst（注入行级安全之后的查询）">
          <div className="tiny" style={{ marginBottom: 5 }}>
            与「AST」页同一种树形结构。标着「注入」的节点是请求里没有的 ——
            它来自模型声明，任何走该模型的查询都必然带上。
            <br />
            这棵树**只读**：注入把原来的 where 往下推了一层，它的 pointer 与请求
            不在同一个坐标系，点了会指错控件。
          </div>
          <AstTree
            root={first.hardenedAst}
            injected={injectedLabels(data?.requestAst.ast ?? null, first.hardenedAst)}
          />
        </Section>
      ) : null}
    </div>
  );
}

function DialectBlock({ dialect, plan }: { dialect: DialectName; plan: SqlPlan | null }) {
  if (!plan) return null;
  return (
    <Section title={`SQL · ${dialect}`}>
      {plan.preamble ? <HighlightedSql sql={plan.preamble} /> : null}
      <HighlightedSql sql={plan.sql} />

      <div className="tiny" style={{ margin: '6px 0 3px' }}>
        每个字面量都是 <code>?</code>。值在下面单独列出 —— SQL 文本里出现请求来的值，就是注入面。
      </div>
      {plan.parameters.length === 0 ? (
        <div className="tiny">没有参数。</div>
      ) : (
        <table className="grid">
          <thead>
            <tr>
              <th style={{ width: 34 }}>#</th>
              <th>value</th>
              <th style={{ width: 96 }}>javaType</th>
            </tr>
          </thead>
          <tbody>
            {plan.parameters.map((p) => (
              <tr key={p.index}>
                <td>{p.index}</td>
                <td>{p.value}</td>
                <td>{p.javaType}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Section>
  );
}

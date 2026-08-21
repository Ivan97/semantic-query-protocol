import { useMemo } from 'react';

import type { AstResponse } from '../../api/types';
import { canonicalJson, pruneForWire } from '../../protocol/canonical';
import { collectControlPointers, ownerOf } from '../../protocol/pointer';
import { useApp } from '../../state/AppContext';
import { useEndpoint } from '../../state/useEndpoint';
import { Badge, Empty } from '../common/ui';
import { AstTree } from './AstTree';

/**
 * AST 视图。
 *
 * 最值得看的是每个谓词节点的 `clause`：一个谓词落 WHERE 还是 HAVING，
 * 是从「字段是不是聚合结果」**推导**出来的，不由调用方标记 ——
 * 标记就必然出现调用方标错、和引擎打架的情况。三种状态各有一种画法：
 * WHERE / HAVING 各一色，`null` 不上色（那是被拆分的容器，本身不属于任何子句）。
 *
 * 点击节点用它的 `pointer` 反向高亮构建器控件，与校验面板共用同一套定位机制。
 */
export function AstPanel() {
  const { api, state, dispatch, incomplete } = useApp();
  const query = state.query;
  const runnable = Boolean(
    api && state.model && query.select.length > 0 && incomplete.length === 0,
  );
  const key = useMemo(
    () => `${canonicalJson(pruneForWire(query))}|${state.dialect}`,
    [query, state.dialect],
  );

  const { data, error, loading } = useEndpoint<AstResponse>(
    runnable && api ? () => api.ast(query, state.dialect) : null,
    key,
  );

  const controls = collectControlPointers(query);
  const focus = (pointer: string) =>
    dispatch({ type: 'setFocus', pointer: ownerOf(pointer, controls) });

  if (incomplete.length > 0) return <IncompleteNotice count={incomplete.length} />;
  if (!runnable) {
    return (
      <div className="column-scroll">
        <Empty>先选模型并加至少一列。</Empty>
      </div>
    );
  }

  return (
    <div className="column-scroll">
      <div className="row wrap" style={{ marginBottom: 6 }}>
        <Badge tone="where">WHERE</Badge>
        <Badge tone="having">HAVING</Badge>
        <Badge tone="dim">null</Badge>
        <span className="tiny">由字段是不是聚合结果推导，调用方无法标记</span>
        {loading ? <span className="tiny">构建中…</span> : null}
      </div>

      {error ? <div className="verdict bad">{error}</div> : null}

      {data && !data.ok ? (
        <div className="verdict bad">
          <code>ok:false</code> → <code>ast: null</code>。结构趟失败，AST 压根没建起来。
        </div>
      ) : null}

      {data?.ast ? (
        <AstTree root={data.ast} onSelect={focus} focusedPointer={state.focus} />
      ) : null}

      {data?.queryHash ? (
        <div className="tiny mono" style={{ marginTop: 8 }}>
          {data.queryHash}
        </div>
      ) : null}
    </div>
  );
}

export function IncompleteNotice({ count }: { count: number }) {
  return (
    <div className="column-scroll">
      <div className="verdict bad">
        表单还有 {count} 处没填完，控制台不会把请求发出去。
      </div>
      <div className="hint-text">
        区间的边界必须显式表态：<code>null</code> 是「我明确不限制」，键缺失是
        「我可能忘了」。schema 把 <code>lower</code> / <code>upper</code> 写成{' '}
        <code>required</code>，就是不让第二种蒙混过去 —— 而控制台明知不合法还发出去，
        不叫「让协议挡住」。左边把那几个边界选成「有值」或「显式无界」即可。
      </div>
    </div>
  );
}

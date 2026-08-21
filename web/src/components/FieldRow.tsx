import { emptyLiteral } from '../protocol/literal';
import { aliasOf, makeLeaf, makeProjection, preferredOp } from '../protocol/mutate';
import { join, ROOT } from '../protocol/pointer';
import type { FieldSpec, Predicate } from '../protocol/types';
import { FieldKind, PredicateType } from '../protocol/types';
import { useApp } from '../state/AppContext';
import { Badge } from './common/ui';

/**
 * 一个字段一行。
 *
 * `selectable:false` / `filterable:false` 的字段**不隐藏**，画成禁用态。
 * 让人看见「这个字段存在但协议不让你碰」，比让它消失有信息量得多 ——
 * 消失了，用户只会以为是自己没找到。
 */
export function FieldRow({ field }: { field: FieldSpec }) {
  const { state, dispatch } = useApp();
  const query = state.query;
  const filterable = field.filterable && field.allowedOps.length > 0;

  const addProjection = () => {
    dispatch({
      type: 'addProjection',
      projection: makeProjection(field, query.select.map(aliasOf)),
    });
  };

  const addFilter = () => {
    const op = preferredOp(field);
    if (!op) return;
    const leaf = makeLeaf(field, op, emptyLiteral(field.type));
    const root = query.where;
    if (!root) {
      // 构建器里根节点统一是一个 AND 组：加第二个条件时不必再改结构。
      dispatch({
        type: 'setRootPredicate',
        node: { type: PredicateType.AND, operands: [leaf] } satisfies Predicate,
      });
      return;
    }
    if (root.type === PredicateType.AND || root.type === PredicateType.OR) {
      dispatch({ type: 'appendOperand', pointer: join(ROOT, 'where'), node: leaf });
      return;
    }
    dispatch({
      type: 'setRootPredicate',
      node: { type: PredicateType.AND, operands: [root, leaf] },
    });
  };

  const disabled = !field.selectable && !filterable;

  return (
    <div className={`field${disabled ? ' disabled' : ''}`}>
      <div className="field-head">
        <span className="field-name">{field.name}</span>
        <Badge tone={field.kind === FieldKind.MEASURE ? 'measure' : 'dimension'}>
          {field.kind === FieldKind.MEASURE ? '度量' : '维度'}
        </Badge>
        <Badge tone="dim">{field.type}</Badge>
        {field.unit ? <Badge tone="dim">{field.unit}</Badge> : null}
        {field.temporal ? <Badge tone="dim">temporal</Badge> : null}
      </div>

      {field.displayName ? <div className="field-display">{field.displayName}</div> : null}

      <div className="ops">
        {field.allowedOps.length === 0 ? (
          <span className="op-chip none" title="allowedOps 为空 —— 默认拒绝，该字段不可用于任何过滤条件">
            allowedOps: ∅
          </span>
        ) : (
          field.allowedOps.map((op) => (
            <span className="op-chip" key={op}>
              {op}
            </span>
          ))
        )}
      </div>

      {field.kind === FieldKind.MEASURE && (field.allowedAggs?.length ?? 0) > 0 ? (
        <div className="ops">
          {(field.allowedAggs ?? []).map((agg) => (
            <span className="op-chip" key={agg} title={agg === field.defaultAgg ? '默认聚合' : ''}>
              {agg}
              {agg === field.defaultAgg ? ' ★' : ''}
            </span>
          ))}
        </div>
      ) : null}

      <div className="field-actions">
        <button
          type="button"
          onClick={addProjection}
          disabled={!field.selectable}
          title={field.selectable ? '加入 select' : 'selectable:false —— 协议声明该字段不可选'}
        >
          + 投影
        </button>
        <button
          type="button"
          onClick={addFilter}
          disabled={!filterable}
          title={
            filterable
              ? `加入筛选条件（默认 ${preferredOp(field)}）`
              : field.filterable
                ? 'allowedOps 为空 —— 默认拒绝'
                : 'filterable:false —— 协议声明该字段不可筛'
          }
        >
          + 筛选
        </button>
      </div>

      {!field.selectable || !filterable ? (
        <div className="tiny" style={{ marginTop: 3 }}>
          {!field.selectable ? '不可选 ' : ''}
          {!field.filterable ? '不可筛' : !filterable ? '无可用运算符' : ''}
        </div>
      ) : null}
    </div>
  );
}

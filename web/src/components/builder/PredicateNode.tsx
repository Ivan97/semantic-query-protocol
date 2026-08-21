import { emptyLiteral } from '../../protocol/literal';
import { makeGroup, makeLeaf, preferredOp } from '../../protocol/mutate';
import { join } from '../../protocol/pointer';
import type { FieldSpec, ModelSpec, Predicate } from '../../protocol/types';
import { PredicateType } from '../../protocol/types';
import { useApp, useControl } from '../../state/AppContext';
import { useCapability } from '../../state/capabilities';
import { Badge, ControlShell } from '../common/ui';
import { PredicateLeaf } from './PredicateLeaf';

/** 谓词树的一个节点。逻辑节点递归渲染子节点，叶子交给 PredicateLeaf。 */
export function PredicateNode({
  model,
  node,
  pointer,
  onRemove,
}: {
  model: ModelSpec;
  node: Predicate;
  pointer: string;
  onRemove?: () => void;
}) {
  const { dispatch } = useApp();
  const control = useControl(pointer);
  const orCap = useCapability('orPredicate');
  const notCap = useCapability('notPredicate');

  const replace = (next: Predicate) => dispatch({ type: 'setPredicate', pointer, node: next });

  const isGroup = node.type === PredicateType.AND || node.type === PredicateType.OR;

  return (
    <ControlShell
      violations={control.violations}
      warnings={control.warnings}
      incomplete={control.incomplete}
      focused={control.focused}
    >
      <div className="row wrap">
        {isGroup ? (
          <select
            value={node.type}
            onChange={(e) => replace({ ...node, type: e.target.value as 'and' | 'or' })}
            title={orCap.blocked ? orCap.reason : undefined}
          >
            <option value="and">AND</option>
            <option value="or" disabled={orCap.blocked}>
              OR{orCap.blocked ? '（引擎不支持）' : ''}
            </option>
          </select>
        ) : node.type === PredicateType.NOT ? (
          <Badge tone="dim">NOT</Badge>
        ) : null}

        {isGroup && node.operands.length === 0 ? (
          <span className="tiny">
            空 {node.type === PredicateType.AND ? 'AND → 恒真' : 'OR → 恒假'}（写进规范的语义）
          </span>
        ) : null}

        <span className="spacer" style={{ flex: 1 }} />
        <button type="button" className="tiny" onClick={control.focus} title="定位">
          ◎
        </button>
        {onRemove ? (
          <button type="button" onClick={onRemove}>
            ✕
          </button>
        ) : null}
      </div>

      {!isGroup && node.type !== PredicateType.NOT ? (
        <PredicateLeaf model={model} node={node} onChange={replace} />
      ) : null}

      {isGroup ? (
        <div className="predicate-children">
          {node.operands.map((child, i) => (
            <PredicateNode
              key={i}
              model={model}
              node={child}
              pointer={join(pointer, 'operands', i)}
              onRemove={() =>
                dispatch({ type: 'removePredicate', pointer: join(pointer, 'operands', i) })
              }
            />
          ))}
          <GroupActions
            model={model}
            onAdd={(child) => dispatch({ type: 'appendOperand', pointer, node: child })}
            notBlocked={notCap.blocked}
            notReason={notCap.reason}
          />
        </div>
      ) : null}

      {node.type === PredicateType.NOT ? (
        <div className="predicate-children">
          <PredicateNode
            model={model}
            node={node.operand}
            pointer={join(pointer, 'operand')}
            onRemove={() => dispatch({ type: 'removePredicate', pointer })}
          />
        </div>
      ) : null}
    </ControlShell>
  );
}

/** 组内的「加一条」。字段下拉里只有 filterable 且有可用运算符的字段。 */
function GroupActions({
  model,
  onAdd,
  notBlocked,
  notReason,
}: {
  model: ModelSpec;
  onAdd: (node: Predicate) => void;
  notBlocked: boolean;
  notReason: string;
}) {
  const usable: FieldSpec[] = model.fields.filter(
    (f) => f.filterable && f.allowedOps.length > 0,
  );

  const addLeaf = (name: string) => {
    const field = usable.find((f) => f.name === name);
    const op = field ? preferredOp(field) : undefined;
    if (!field || !op) return;
    onAdd(makeLeaf(field, op, emptyLiteral(field.type)));
  };

  return (
    <div className="row wrap" style={{ marginTop: 3 }}>
      <select value="" onChange={(e) => addLeaf(e.target.value)}>
        <option value="" disabled>
          + 条件…
        </option>
        {usable.map((f) => (
          <option key={f.name} value={f.name}>
            {f.name} · {f.allowedOps.join('/')}
          </option>
        ))}
      </select>
      <button type="button" onClick={() => onAdd(makeGroup('and'))}>
        + 分组
      </button>
      <button
        type="button"
        disabled={notBlocked}
        title={notBlocked ? notReason : '取反。注意 NOT 一律不覆盖分区裁剪'}
        onClick={() => {
          const first = usable[0];
          const op = first ? preferredOp(first) : undefined;
          if (!first || !op) return;
          onAdd({
            type: PredicateType.NOT,
            operand: makeLeaf(first, op, emptyLiteral(first.type)),
          });
        }}
      >
        + NOT
      </button>
    </div>
  );
}

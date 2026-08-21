import { emptyLiteral } from '../../protocol/literal';
import { makeLeaf } from '../../protocol/mutate';
import { OperandShape, opMeta } from '../../protocol/ops';
import type { Between, FieldSpec, Literal, ModelSpec, Predicate } from '../../protocol/types';
import { PredicateType } from '../../protocol/types';
import { useCapability } from '../../state/capabilities';
import { Badge } from '../common/ui';
import { BetweenInput } from './BetweenInput';
import { LiteralInput } from './LiteralInput';

/**
 * 叶子谓词的编辑器。
 *
 * **运算符下拉里只出现 `field.allowedOps` 里的项。** 不在列表里的运算符
 * 一个都不渲染 —— 渲染了再被后端拒绝，等于把协议的保证退化成了提示。
 */
export function PredicateLeaf({
  model,
  node,
  onChange,
}: {
  model: ModelSpec;
  node: Predicate;
  onChange: (next: Predicate) => void;
}) {
  const leaf = node as Extract<Predicate, { field: string }>;
  const field = model.fields.find((f) => f.name === leaf.field);
  const ignoreCaseCap = useCapability('caseInsensitiveMatch');

  if (!field) {
    return (
      <div className="row">
        <span className="field-name">{leaf.field}</span>
        <Badge tone="unsupported">模型里没有这个字段</Badge>
      </div>
    );
  }

  const changeOp = (op: string) => {
    onChange(makeLeaf(field, op, carryValue(node) ?? emptyLiteral(field.type)));
  };

  return (
    <div>
      <div className="row wrap">
        <span className="field-name">{field.name}</span>
        <select value={node.type} onChange={(e) => changeOp(e.target.value)}>
          {/* 唯一的选项来源。字段声明什么，这里就有什么。 */}
          {field.allowedOps.map((op) => (
            <option key={op} value={op}>
              {opMeta(op).label === op ? op : `${opMeta(op).label} (${op})`}
            </option>
          ))}
        </select>
        {field.allowedOps.length === 1 ? (
          <span className="tiny" title="该字段只声明了一个运算符">
            仅此一项
          </span>
        ) : null}
      </div>

      <ValueEditor
        field={field}
        model={model}
        node={node}
        onChange={onChange}
        ignoreCaseBlocked={ignoreCaseCap.blocked}
        ignoreCaseReason={ignoreCaseCap.reason}
      />
    </div>
  );
}

function carryValue(node: Predicate): Literal | null {
  if ('value' in node && node.value) return node.value;
  if ('values' in node && node.values.length > 0) return node.values[0] ?? null;
  if (node.type === PredicateType.BETWEEN && node.lower) return node.lower;
  return null;
}

function ValueEditor({
  field,
  model,
  node,
  onChange,
  ignoreCaseBlocked,
  ignoreCaseReason,
}: {
  field: FieldSpec;
  model: ModelSpec;
  node: Predicate;
  onChange: (next: Predicate) => void;
  ignoreCaseBlocked: boolean;
  ignoreCaseReason: string;
}) {
  const shape = opMeta(node.type).shape;

  switch (shape) {
    case OperandShape.NONE:
      return <div className="tiny">无值运算符</div>;

    case OperandShape.SINGLE: {
      if (!('value' in node)) return null;
      return (
        <div style={{ marginTop: 3 }}>
          <LiteralInput
            field={field}
            value={node.value}
            suggest
            onChange={(value) => onChange({ ...node, value })}
          />
        </div>
      );
    }

    case OperandShape.LIST: {
      if (!('values' in node)) return null;
      return (
        <div style={{ marginTop: 3 }}>
          {node.values.map((literal, i) => (
            <div className="row" key={i} style={{ marginBottom: 2 }}>
              <LiteralInput
                field={field}
                value={literal}
                suggest
                onChange={(next) =>
                  onChange({ ...node, values: node.values.map((v, j) => (j === i ? next : v)) })
                }
              />
              <button
                type="button"
                onClick={() => onChange({ ...node, values: node.values.filter((_, j) => j !== i) })}
              >
                ✕
              </button>
            </div>
          ))}
          <button
            type="button"
            onClick={() => onChange({ ...node, values: [...node.values, emptyLiteral(field.type)] })}
          >
            + 值
          </button>
          {node.values.length === 0 ? (
            <span className="tiny" style={{ marginLeft: 6 }}>
              空列表会报 <code>IN_LIST_EMPTY</code>
            </span>
          ) : null}
        </div>
      );
    }

    case OperandShape.RANGE:
      return (
        <BetweenInput
          field={field}
          node={node as Between}
          onChange={(next) => onChange(next)}
        />
      );

    case OperandShape.PATTERN: {
      if (!('pattern' in node)) return null;
      const meta = opMeta(node.type);
      return (
        <div className="row wrap" style={{ marginTop: 3 }}>
          <input
            value={node.pattern}
            placeholder="138%"
            onChange={(e) => onChange({ ...node, pattern: e.target.value })}
          />
          {meta.escapeRequired ? (
            <label className="tiny row" title="like 不显式声明 escape 会报 LIKE_ESCAPE_REQUIRED">
              escape
              <input
                value={node.escape ?? ''}
                style={{ width: 34 }}
                onChange={(e) => onChange({ ...node, escape: e.target.value })}
              />
            </label>
          ) : null}
          <label
            className="tiny row"
            title={ignoreCaseBlocked ? ignoreCaseReason : '触发 caseInsensitiveMatch 能力检查'}
          >
            <input
              type="checkbox"
              checked={node.ignoreCase === true}
              disabled={ignoreCaseBlocked}
              onChange={(e) => onChange({ ...node, ignoreCase: e.target.checked })}
            />
            ignoreCase
          </label>
        </div>
      );
    }

    default: {
      // `x:` 扩展运算符：元数与值类型由模型的 operators 声明。
      const declared = (model.operators ?? []).find((op) => op.name === node.type);
      const args = ('args' in node ? node.args : undefined) ?? [];
      return (
        <div style={{ marginTop: 3 }}>
          <div className="tiny">
            {declared
              ? `声明元数 ${declared.arity} · 值类型 [${declared.valueTypes.join(', ')}]${declared.description ? ` · ${declared.description}` : ''}`
              : '模型里没有声明这个扩展运算符'}
          </div>
          {args.map((literal, i) => (
            <div className="row" key={i} style={{ marginTop: 2 }}>
              <LiteralInput
                field={{ ...field, type: declared?.valueTypes[i] ?? field.type }}
                value={literal}
                onChange={(next) =>
                  onChange({
                    ...node,
                    args: args.map((v, j) => (j === i ? next : v)),
                  } as Predicate)
                }
              />
              <button
                type="button"
                onClick={() =>
                  onChange({ ...node, args: args.filter((_, j) => j !== i) } as Predicate)
                }
              >
                ✕
              </button>
            </div>
          ))}
          <button
            type="button"
            style={{ marginTop: 2 }}
            onClick={() =>
              onChange({
                ...node,
                args: [...args, emptyLiteral(declared?.valueTypes[args.length] ?? field.type)],
              } as Predicate)
            }
          >
            + 参数
          </button>
        </div>
      );
    }
  }
}

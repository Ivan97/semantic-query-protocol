import { BoundState, boundState } from '../../protocol/completeness';
import { emptyLiteral } from '../../protocol/literal';
import { omitBound } from '../../protocol/mutate';
import type { Between, FieldSpec } from '../../protocol/types';
import { LiteralInput } from './LiteralInput';

/**
 * 区间编辑器 —— 这个控件存在的全部理由是把**三种状态**画出来：
 *
 *   有值      `"lower": {"t":"date","v":"2026-08-01"}`   ✅ 发得出去
 *   显式无界  `"lower": null`                            ✅ 发得出去
 *   未设置    没有 `lower` 这个键                          ⛔ 表单未完成，不发
 *
 * `schema/query.schema.json` 把 `lower` / `upper` 写成 `required`，所以第三种
 * 状态会被后端拒（`BETWEEN_BOUND_MISSING`）。但控制台不靠那一趟往返来教育用户：
 * 明知不合法还发出去，不叫「让协议挡住」。新加的区间**默认上界就是未设置** ——
 * 逼一次显式决定，而不是替用户默认成「不限制」。
 */

const LABEL: Record<BoundState, string> = {
  value: '有值',
  unbounded: '显式无界 (null)',
  missing: '未设置 ⛔',
};

const TITLE: Record<BoundState, string> = {
  value: '边界是一个类型化字面量',
  unbounded: 'null 表示明确不限制 —— 意图是「我知道我不限制」，是合法查询',
  missing: '键整个不存在 —— 表达的是「可能忘了传」，表单未完成，控制台不会提交',
};

export function BetweenInput({
  field,
  node,
  onChange,
}: {
  field: FieldSpec;
  node: Between;
  onChange: (next: Between) => void;
}) {
  const renderSide = (side: 'lower' | 'upper') => {
    const state = boundState(node, side);
    const inclusiveKey = side === 'lower' ? 'lowerInclusive' : 'upperInclusive';
    // 缺省是半开 [lower, upper)：实测后端生成的是 `>= ?` 与 `< ?`。
    const inclusive =
      side === 'lower' ? node.lowerInclusive !== false : node.upperInclusive === true;
    const bound = (node as Partial<Between>)[side];

    const setState = (next: BoundState) => {
      if (next === BoundState.MISSING) {
        onChange(omitBound(node, side));
        return;
      }
      onChange({
        ...node,
        [side]: next === BoundState.UNBOUNDED ? null : emptyLiteral(field.type),
      });
    };

    return (
      <div className="row wrap" key={side} style={{ marginTop: 3 }}>
        <span className="tiny" style={{ width: 42 }}>
          {side}
        </span>
        <select
          value={state}
          title={TITLE[state]}
          style={state === BoundState.MISSING ? { borderColor: 'var(--error)' } : undefined}
          onChange={(e) => setState(e.target.value as BoundState)}
        >
          {Object.values(BoundState).map((s) => (
            <option key={s} value={s} title={TITLE[s]}>
              {LABEL[s]}
            </option>
          ))}
        </select>

        {state === BoundState.VALUE && bound ? (
          <LiteralInput
            field={field}
            value={bound}
            onChange={(literal) => onChange({ ...node, [side]: literal })}
          />
        ) : null}

        <label className="tiny row" title="包含 / 不包含该边界">
          <input
            type="checkbox"
            checked={inclusive}
            disabled={state !== BoundState.VALUE}
            onChange={(e) => onChange({ ...node, [inclusiveKey]: e.target.checked })}
          />
          {side === 'lower' ? (inclusive ? '[' : '(') : inclusive ? ']' : ')'} 包含
        </label>
      </div>
    );
  };

  return (
    <div>
      {renderSide('lower')}
      {renderSide('upper')}
      <div className="tiny" style={{ marginTop: 2 }}>
        缺省是半开 <code>[lower, upper)</code>。「未设置」与「显式无界」是两回事：
        前者是没填完的表单，后者是一个明确的决定。
      </div>
    </div>
  );
}

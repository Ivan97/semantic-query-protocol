import { AGG_LABEL, GRANULARITY_LABEL } from '../../protocol/ops';
import { emptyLiteral } from '../../protocol/literal';
import { makeLeaf, preferredOp } from '../../protocol/mutate';
import { join, ROOT } from '../../protocol/pointer';
import type { Agg, Granularity, ModelSpec, Projection } from '../../protocol/types';
import { FieldKind, Granularity as G, Scope } from '../../protocol/types';
import { useApp, useControl } from '../../state/AppContext';
import { useCapability } from '../../state/capabilities';
import { Badge, ControlShell } from '../common/ui';
import { PredicateNode } from './PredicateNode';

/** 一个投影 = 一个输出列。维度与度量共用这一行，因为它们本质是同一件事。 */
export function ProjectionRow({
  model,
  projection,
  index,
  total,
}: {
  model: ModelSpec;
  projection: Projection;
  index: number;
  total: number;
}) {
  const { dispatch } = useApp();
  const pointer = join(ROOT, 'select', index);
  const control = useControl(pointer);
  const scopeCap = useCapability('scopeAll');
  const compareCap = useCapability('comparePeriod');
  const fillCap = useCapability('timeFill');
  const filteredCap = useCapability('filteredMeasure');

  const name = projection.kind === FieldKind.MEASURE ? projection.measure : projection.field;
  const field = model.fields.find((f) => f.name === name);
  const update = (next: Projection) =>
    dispatch({ type: 'updateProjection', index, projection: next });

  return (
    <ControlShell
      violations={control.violations}
      warnings={control.warnings}
      focused={control.focused}
    >
      <div className="row wrap">
        <Badge tone={projection.kind === FieldKind.MEASURE ? 'measure' : 'dimension'}>
          {projection.kind === FieldKind.MEASURE ? '度量' : '维度'}
        </Badge>
        <span className="field-name">{name}</span>
        {field?.unit ? <Badge tone="dim">{field.unit}</Badge> : null}
        <span className="spacer" style={{ flex: 1 }} />
        <button type="button" disabled={index === 0} onClick={() => dispatch({ type: 'moveProjection', from: index, to: index - 1 })}>
          ↑
        </button>
        <button
          type="button"
          disabled={index === total - 1}
          onClick={() => dispatch({ type: 'moveProjection', from: index, to: index + 1 })}
        >
          ↓
        </button>
        <button type="button" onClick={() => dispatch({ type: 'removeProjection', index })}>
          ✕
        </button>
      </div>

      <div className="row wrap" style={{ marginTop: 3 }}>
        <label className="tiny row">
          as
          <input
            value={projection.as ?? ''}
            style={{ width: 92 }}
            onChange={(e) => update({ ...projection, as: e.target.value })}
          />
        </label>

        {projection.kind === FieldKind.MEASURE ? (
          <>
            <label className="tiny row" title="可选项来自 allowedAggs，默认值来自 defaultAgg">
              agg
              <select
                value={projection.agg ?? field?.defaultAgg ?? ''}
                onChange={(e) => update({ ...projection, agg: e.target.value as Agg })}
              >
                {(field?.allowedAggs ?? []).map((agg) => (
                  <option key={agg} value={agg}>
                    {AGG_LABEL[agg]} ({agg}){agg === field?.defaultAgg ? ' ★' : ''}
                  </option>
                ))}
              </select>
            </label>

            <label
              className="tiny row"
              title={scopeCap.blocked ? scopeCap.reason : 'scope=all 就是列表底部那一行「合计」'}
            >
              scope
              <select
                value={projection.scope ?? Scope.PAGE}
                onChange={(e) => update({ ...projection, scope: e.target.value as Scope })}
              >
                <option value={Scope.PAGE}>page</option>
                <option value={Scope.ALL} disabled={scopeCap.blocked}>
                  all{scopeCap.blocked ? '（引擎不支持）' : ''}
                </option>
              </select>
            </label>

            <button
              type="button"
              disabled={compareCap.blocked}
              title={compareCap.blocked ? compareCap.reason : '同环比修饰符'}
              onClick={() => update({ ...projection, compare: { offset: 'P1M', output: 'ratio' } })}
            >
              + compare
            </button>

            <button
              type="button"
              disabled={filteredCap.blocked || !!projection.where}
              title={
                filteredCap.blocked
                  ? filteredCap.reason
                  : 'filtered measure → SUM(CASE WHEN … END)'
              }
              onClick={() => {
                const usable = model.fields.find(
                  (f) => f.kind === FieldKind.DIMENSION && f.filterable && f.allowedOps.length > 0,
                );
                const op = usable ? preferredOp(usable) : undefined;
                if (!usable || !op) return;
                dispatch({
                  type: 'setMeasureFilter',
                  index,
                  node: makeLeaf(usable, op, emptyLiteral(usable.type)),
                });
              }}
            >
              + 条件
            </button>
          </>
        ) : (
          <>
            <label
              className="tiny row"
              title={
                field?.temporal
                  ? '时间粒度'
                  : '非时间维度设置 granularity 会报 GRANULARITY_ON_NON_TEMPORAL'
              }
            >
              granularity
              <select
                value={projection.granularity ?? ''}
                disabled={!field?.temporal}
                onChange={(e) => {
                  const next = { ...projection };
                  if (e.target.value) next.granularity = e.target.value as Granularity;
                  else delete next.granularity;
                  update(next);
                }}
              >
                <option value="">（无）</option>
                {Object.values(G).map((g) => (
                  <option key={g} value={g}>
                    {GRANULARITY_LABEL[g]} ({g})
                  </option>
                ))}
              </select>
            </label>

            <label className="tiny row" title={fillCap.blocked ? fillCap.reason : '时间缺口补齐'}>
              <input
                type="checkbox"
                checked={!!projection.fill}
                disabled={fillCap.blocked || !field?.temporal}
                onChange={(e) => {
                  const next = { ...projection };
                  if (e.target.checked) next.fill = { mode: 'zero' };
                  else delete next.fill;
                  update(next);
                }}
              />
              fill
            </label>
          </>
        )}
      </div>

      {projection.kind === FieldKind.MEASURE && projection.where ? (
        <div className="predicate-children" style={{ marginTop: 4 }}>
          <div className="tiny">filtered measure 的条件作用在明细行上（WHERE 侧语义）</div>
          <PredicateNode
            model={model}
            node={projection.where}
            pointer={join(pointer, 'where')}
            onRemove={() => dispatch({ type: 'setMeasureFilter', index, node: null })}
          />
        </div>
      ) : null}
    </ControlShell>
  );
}

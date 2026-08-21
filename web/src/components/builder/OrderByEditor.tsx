import { aliasOf } from '../../protocol/mutate';
import { join, ROOT } from '../../protocol/pointer';
import type { Direction, NullsOrder, Query } from '../../protocol/types';
import { useApp, useControl } from '../../state/AppContext';
import { useCapability } from '../../state/capabilities';
import { ControlShell } from '../common/ui';

/** 排序引用的是**输出列别名**，不是字段名 —— 与 select 的别名同一套坐标。 */
export function OrderByEditor({ query }: { query: Query }) {
  const { dispatch } = useApp();
  const nullsCap = useCapability('nullsOrdering');
  const aliases = query.select.map(aliasOf);
  const terms = query.orderBy ?? [];

  return (
    <div>
      {terms.map((_, index) => (
        <OrderTerm key={index} index={index} aliases={aliases} />
      ))}
      <button
        type="button"
        disabled={aliases.length === 0}
        onClick={() =>
          dispatch({ type: 'addOrderBy', term: { ref: aliases[0] ?? '', direction: 'desc' } })
        }
      >
        + 排序
      </button>
      {nullsCap.support === 'emulated' ? (
        <div className="tiny" style={{ marginTop: 3 }}>
          {nullsCap.reason}
        </div>
      ) : null}
    </div>
  );
}

function OrderTerm({ index, aliases }: { index: number; aliases: string[] }) {
  const { state, dispatch } = useApp();
  const pointer = join(ROOT, 'orderBy', index);
  const control = useControl(pointer);
  const nullsCap = useCapability('nullsOrdering');
  const term = (state.query.orderBy ?? [])[index];
  if (!term) return null;

  const update = (patch: Partial<typeof term>) =>
    dispatch({ type: 'updateOrderBy', index, term: { ...term, ...patch } });

  return (
    <ControlShell
      violations={control.violations}
      warnings={control.warnings}
      focused={control.focused}
    >
      <div className="row wrap">
        <select value={term.ref} onChange={(e) => update({ ref: e.target.value })}>
          {aliases.includes(term.ref) ? null : <option value={term.ref}>{term.ref}</option>}
          {aliases.map((alias) => (
            <option key={alias} value={alias}>
              {alias}
            </option>
          ))}
        </select>
        <select
          value={term.direction ?? 'asc'}
          onChange={(e) => update({ direction: e.target.value as Direction })}
        >
          <option value="asc">asc</option>
          <option value="desc">desc</option>
        </select>
        <select
          value={term.nulls ?? ''}
          disabled={nullsCap.blocked}
          title={nullsCap.reason}
          onChange={(e) => {
            const next = { ...term };
            if (e.target.value) next.nulls = e.target.value as NullsOrder;
            else delete next.nulls;
            dispatch({ type: 'updateOrderBy', index, term: next });
          }}
        >
          <option value="">nulls（默认）</option>
          <option value="first">nulls first</option>
          <option value="last">nulls last</option>
        </select>
        <span className="spacer" style={{ flex: 1 }} />
        <button type="button" onClick={() => dispatch({ type: 'removeOrderBy', index })}>
          ✕
        </button>
      </div>
    </ControlShell>
  );
}

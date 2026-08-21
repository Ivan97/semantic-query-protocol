import { Fragment } from 'react';

import { join, ROOT } from '../../protocol/pointer';
import type { HintSpec, HintValue, ModelSpec } from '../../protocol/types';
import { useApp, useControl } from '../../state/AppContext';
import { useCapability } from '../../state/capabilities';
import { ControlShell, DiagnosticList } from '../common/ui';

/** 分页 · 身份段 · 执行段。三段职责严格分离，所以分成三个块来编辑。 */
export function MetaEditor({ model }: { model: ModelSpec }) {
  return (
    <>
      <PageEditor model={model} />
      <ContextEditor />
      <OptionsEditor model={model} />
    </>
  );
}

function PageEditor({ model }: { model: ModelSpec }) {
  const { state, dispatch } = useApp();
  const control = useControl(join(ROOT, 'page'));
  const cursorCap = useCapability('cursorPagination');
  const page = state.query.page ?? {};

  return (
    <ControlShell
      violations={control.violations}
      warnings={control.warnings}
      focused={control.focused}
    >
      <div className="grid-2">
        <span className="tiny">limit</span>
        <span className="row">
          <input
            type="number"
            value={page.limit ?? ''}
            style={{ width: 90 }}
            onChange={(e) =>
              dispatch({
                type: 'setPage',
                page: { ...page, limit: e.target.value === '' ? undefined : Number(e.target.value) },
              })
            }
          />
          <span className="tiny">上限 {model.limits?.maxSize ?? '—'}</span>
        </span>

        <span className="tiny">cursor</span>
        <span className="row">
          <input
            value={page.cursor ?? ''}
            placeholder="引擎自定义的黑盒，协议只承诺原样传回"
            disabled={cursorCap.blocked}
            title={cursorCap.reason}
            onChange={(e) =>
              dispatch({
                type: 'setPage',
                page: { ...page, cursor: e.target.value || undefined },
              })
            }
          />
        </span>
      </div>
      <div className="tiny" style={{ marginTop: 3 }}>
        游标分页，不是 offset —— 跨方言适配才是主因（MaxCompute 没有 offset 语义）。
      </div>
    </ControlShell>
  );
}

function ContextEditor() {
  const { state, dispatch } = useApp();
  const control = useControl(join(ROOT, 'context'));
  const context = state.query.context ?? {};

  return (
    <ControlShell
      violations={control.violations}
      warnings={control.warnings}
      focused={control.focused}
    >
      <div className="grid-2">
        {(['tenant', 'actor', 'purpose'] as const).map((key) => (
          <ContextField key={key} name={key} value={context[key] ?? ''} onChange={(v) =>
            dispatch({ type: 'setContext', context: { ...context, [key]: v } })
          } />
        ))}
      </div>
      <div className="tiny" style={{ marginTop: 3 }}>
        三个字段全部必填。行级权限按 <code>actor</code> 下推，成本按{' '}
        <code>tenant + purpose</code> 归集 —— 做成可选事后是补不上的。
      </div>
    </ControlShell>
  );
}

function ContextField({
  name,
  value,
  onChange,
}: {
  name: 'tenant' | 'actor' | 'purpose';
  value: string;
  onChange: (value: string) => void;
}) {
  // context 的三个字段各自是一个控件：CONTEXT_REQUIRED 的 target 精确到
  // `/context/tenant`，就该落在那一个输入框上，而不是笼统地圈住整块。
  const control = useControl(join(ROOT, 'context', name));
  const bad = control.violations.length > 0;
  return (
    <>
      <span className="tiny" style={bad ? { color: 'var(--error)' } : undefined}>
        {name}
      </span>
      <span>
        <input
          value={value}
          onChange={(e) => onChange(e.target.value)}
          style={bad ? { borderColor: 'var(--error)' } : undefined}
        />
        <DiagnosticList violations={control.violations} warnings={control.warnings} />
      </span>
    </>
  );
}

function OptionsEditor({ model }: { model: ModelSpec }) {
  const { state, dispatch } = useApp();
  const control = useControl(join(ROOT, 'options'));
  const options = state.query.options ?? {};
  const declared = model.engine?.hints ?? [];
  const hints = options.hints ?? {};

  return (
    <ControlShell
      violations={control.violations}
      warnings={control.warnings}
      focused={control.focused}
    >
      <div className="grid-2">
        {(['waitMs', 'timeoutMs', 'maxBytesScanned'] as const).map((key) => (
          <Fragment key={key}>
            <span className="tiny">{key}</span>
            <input
              type="number"
              value={options[key] ?? ''}
              style={{ width: 130 }}
              onChange={(e) =>
                dispatch({
                  type: 'setOptions',
                  options: {
                    ...options,
                    [key]: e.target.value === '' ? undefined : Number(e.target.value),
                  },
                })
              }
            />
          </Fragment>
        ))}
      </div>

      <div className="tiny" style={{ marginTop: 6, marginBottom: 3 }}>
        hints 白名单 —— 只有引擎画像声明过的名字才能出现，且一律是协议中立的语义名。
        {declared.length === 0 ? '（该模型没有引擎画像，任何 hint 都是未声明的）' : null}
      </div>
      {declared.map((spec) => (
        <HintRow
          key={spec.name}
          spec={spec}
          value={hints[spec.name]}
          onChange={(value) => dispatch({ type: 'setHint', name: spec.name, value })}
        />
      ))}
    </ControlShell>
  );
}

function HintRow({
  spec,
  value,
  onChange,
}: {
  spec: HintSpec;
  value: HintValue | undefined;
  onChange: (value: HintValue | null) => void;
}) {
  const enabled = value !== undefined;
  const range =
    spec.type === 'int'
      ? `[${spec.min ?? '-∞'}, ${spec.max ?? '∞'}]${spec.unit ? ` ${spec.unit}` : ''}`
      : spec.type === 'string' && spec.values
        ? `[${spec.values.join(' | ')}]`
        : spec.type;

  return (
    <div className="row wrap" style={{ marginBottom: 2 }}>
      <label className="tiny row" style={{ width: 128 }} title={spec.description}>
        <input
          type="checkbox"
          checked={enabled}
          onChange={(e) => onChange(e.target.checked ? defaultHintValue(spec) : null)}
        />
        {spec.name}
      </label>
      {enabled ? renderHintInput(spec, value, onChange) : null}
      <span className="tiny">{range}</span>
    </div>
  );
}

function defaultHintValue(spec: HintSpec): HintValue {
  if (spec.type === 'int') return spec.min ?? 0;
  if (spec.type === 'bool') return false;
  return spec.values?.[0] ?? '';
}

function renderHintInput(
  spec: HintSpec,
  value: HintValue | undefined,
  onChange: (value: HintValue) => void,
) {
  if (spec.type === 'bool') {
    return (
      <select value={String(value)} onChange={(e) => onChange(e.target.value === 'true')}>
        <option value="true">true</option>
        <option value="false">false</option>
      </select>
    );
  }
  if (spec.type === 'string' && spec.values) {
    return (
      <select value={String(value ?? '')} onChange={(e) => onChange(e.target.value)}>
        {spec.values.map((v) => (
          <option key={v} value={v}>
            {v}
          </option>
        ))}
      </select>
    );
  }
  return (
    <input
      type={spec.type === 'int' ? 'number' : 'text'}
      value={String(value ?? '')}
      style={{ width: 96 }}
      onChange={(e) => onChange(spec.type === 'int' ? Number(e.target.value) : e.target.value)}
    />
  );
}

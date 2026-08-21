import type { EnginesResponse } from '../../api/types';
import { CAPABILITY_TRIGGER } from '../../protocol/ops';
import { Capability, Support, type EngineSpec } from '../../protocol/types';
import { useApp } from '../../state/AppContext';
import { useEndpoint } from '../../state/useEndpoint';
import { Badge, Empty, Section, SupportBadge } from '../common/ui';

const ALL_CAPABILITIES = Object.values(Capability);

/**
 * 引擎能力面板。
 *
 * 三态：`native` / `emulated` / `unsupported`。**没有第四种「静默降级」** ——
 * 引擎自作主张地把不支持的语义换成近似实现，是最难查的一类 bug：
 * 结果悄悄不对，没人会来报障。
 *
 * 每一行都注明「触发它的查询特性」，因为 unsupported 的意义是让构建器里
 * 那个控件在点「运行」之前就禁用掉。
 */
export function EnginePanel() {
  const { api, state } = useApp();
  const { data, error, loading } = useEndpoint<EnginesResponse>(
    api ? () => api.engines() : null,
    api ? 'engines' : 'none',
  );

  const modelEngine = state.model?.engine?.family ?? null;

  return (
    <div className="column-scroll">
      {error ? <div className="verdict bad">{error}</div> : null}
      {loading ? <Empty>加载中…</Empty> : null}

      <div className="hint-text" style={{ marginBottom: 8 }}>
        当前模型
        {modelEngine ? (
          <>
            {' '}
            绑定的引擎画像是 <code>{modelEngine}</code>，构建器里的控件按它禁用。
          </>
        ) : (
          <>
            {' '}
            <strong>没有声明引擎画像</strong> —— 能力检查整体关闭，存量模型不受影响。
            但 hint 仍然一律拒绝：hint 的默认必须永远是拒绝，否则自由透传就从后门溜回来了。
          </>
        )}
      </div>

      {(data?.engines ?? []).map((engine) => (
        <EngineBlock key={engine.family} engine={engine} active={engine.family === modelEngine} />
      ))}
    </div>
  );
}

function EngineBlock({ engine, active }: { engine: EngineSpec; active: boolean }) {
  return (
    <Section
      title={`${engine.family}${active ? ' · 当前模型使用' : ''}`}
      actions={active ? <Badge tone="native">active</Badge> : null}
    >
      <table className="cap-table">
        <thead>
          <tr>
            <th style={{ width: 150 }}>能力</th>
            <th style={{ width: 96 }}>状态</th>
            <th>触发它的查询特性</th>
          </tr>
        </thead>
        <tbody>
          {ALL_CAPABILITIES.map((name) => {
            // 一旦声明引擎画像，未列出的能力 = unsupported。默认拒绝。
            const support = engine.capabilities[name] ?? Support.UNSUPPORTED;
            return (
              <tr key={name}>
                <td className="cap-name">{name}</td>
                <td>
                  <SupportBadge support={support} />
                </td>
                <td className="tiny mono">{CAPABILITY_TRIGGER[name] ?? '—'}</td>
              </tr>
            );
          })}
        </tbody>
      </table>

      <div className="tiny" style={{ marginTop: 8, marginBottom: 4 }}>
        hint 白名单 —— 名字是协议中立的语义名，不是引擎原生名。未声明即拒绝。
      </div>
      <table className="cap-table">
        <thead>
          <tr>
            <th style={{ width: 150 }}>name</th>
            <th style={{ width: 96 }}>type</th>
            <th>取值范围</th>
          </tr>
        </thead>
        <tbody>
          {engine.hints.map((hint) => (
            <tr key={hint.name}>
              <td className="cap-name">{hint.name}</td>
              <td className="tiny">{hint.type}</td>
              <td className="tiny">
                {hint.type === 'int'
                  ? `[${hint.min ?? '-∞'}, ${hint.max ?? '∞'}]${hint.unit ? ` ${hint.unit}` : ''}`
                  : hint.values
                    ? hint.values.join(' | ')
                    : '—'}
                {hint.description ? ` · ${hint.description}` : ''}
              </td>
            </tr>
          ))}
          {engine.hints.length === 0 ? (
            <tr>
              <td colSpan={3} className="tiny">
                没有声明任何 hint。
              </td>
            </tr>
          ) : null}
        </tbody>
      </table>
    </Section>
  );
}

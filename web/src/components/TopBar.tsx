import { DataSource, MOCK_AVAILABLE } from '../api';
import { DialectName } from '../protocol/types';
import { useApp } from '../state/AppContext';
import { Badge } from './common/ui';

/** 顶栏：数据源开关、方言选择、后端健康状态。 */
export function TopBar() {
  const { dataSource, setDataSource, health, state, dispatch, connectionError } = useApp();

  return (
    <header className="topbar">
      <h1>SQP 控制台</h1>
      <span className="tagline">
        分析查询协议里，所有默认值都倾向「拒绝」和「报错」—— 这个界面把它挡住的东西画出来
      </span>
      <span className="spacer" />

      <span className="row">
        <span className="tiny">方言</span>
        <select
          value={state.dialect}
          onChange={(e) => dispatch({ type: 'setDialect', dialect: e.target.value as DialectName })}
        >
          {Object.values(DialectName).map((d) => (
            <option key={d} value={d}>
              {d}
            </option>
          ))}
        </select>
      </span>

      {health ? (
        <span className="row" title="mysql:false 时执行按钮禁用，但校验 / SQL 预览 / AST 仍然可用">
          <Badge tone={health.mysql ? 'native' : 'unsupported'}>
            mysql {health.mysql ? 'up' : 'down'}
          </Badge>
        </span>
      ) : connectionError ? (
        <Badge tone="unsupported" title={connectionError}>
          后端未连接
        </Badge>
      ) : (
        <Badge tone="dim">连接中…</Badge>
      )}

      {MOCK_AVAILABLE ? (
        <span className="switch" title="mock 严格按 web/API.md 造响应，后端没起来也能完整演示">
          <button
            type="button"
            aria-pressed={dataSource === DataSource.MOCK}
            onClick={() => setDataSource(DataSource.MOCK)}
          >
            mock
          </button>
          <button
            type="button"
            aria-pressed={dataSource === DataSource.BACKEND}
            onClick={() => setDataSource(DataSource.BACKEND)}
          >
            后端
          </button>
        </span>
      ) : (
        <Badge tone="dim">后端</Badge>
      )}
    </header>
  );
}

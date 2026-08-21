import { useState, type ReactNode } from 'react';

import { canonicalJson, pruneForWire, semanticSegment } from '../../protocol/canonical';
import { useApp } from '../../state/AppContext';
import { AstPanel } from './AstPanel';
import { CompactPanel } from './CompactPanel';
import { EnginePanel } from './EnginePanel';
import { ResultPanel } from './ResultPanel';
import { SqlPanel } from './SqlPanel';
import { ValidationPanel } from './ValidationPanel';

const Tab = {
  VALIDATE: 'validate',
  SQL: 'sql',
  AST: 'ast',
  RESULT: 'result',
  ENGINE: 'engine',
  COMPACT: 'compact',
  JSON: 'json',
} as const;
type Tab = (typeof Tab)[keyof typeof Tab];

const LABEL: Record<Tab, string> = {
  validate: '校验',
  sql: 'SQL 预览',
  ast: 'AST',
  result: '结果',
  engine: '引擎能力',
  compact: '紧凑形式',
  json: '请求体',
};

/** 右栏：所有面板。每个面板对应协议的一条设计决定，见 README。 */
export function PanelTabs() {
  const [tab, setTab] = useState<Tab>(Tab.VALIDATE);
  const { violations, warnings } = useApp();

  return (
    <div className="column">
      <div className="tabs" role="tablist">
        {Object.values(Tab).map((value) => (
          <button
            key={value}
            type="button"
            role="tab"
            aria-selected={tab === value}
            onClick={() => setTab(value)}
          >
            {LABEL[value]}
            {value === Tab.VALIDATE ? (
              <span className={`tab-count ${violations.length > 0 ? 'error' : 'ok'}`}>
                {violations.length > 0 ? violations.length : warnings.length > 0 ? `!${warnings.length}` : '✓'}
              </span>
            ) : null}
          </button>
        ))}
      </div>
      <PanelBody tab={tab} />
    </div>
  );
}

function PanelBody({ tab }: { tab: Tab }): ReactNode {
  switch (tab) {
    case Tab.VALIDATE:
      return <ValidationPanel />;
    case Tab.SQL:
      return <SqlPanel />;
    case Tab.AST:
      return <AstPanel />;
    case Tab.RESULT:
      return <ResultPanel />;
    case Tab.ENGINE:
      return <EnginePanel />;
    case Tab.COMPACT:
      return <CompactPanel />;
    case Tab.JSON:
      return <JsonPanel />;
  }
}

/** 实际发出去的请求体，以及参与指纹的那一段。 */
function JsonPanel() {
  const { state, queryHash } = useApp();
  const wire = pruneForWire(state.query);

  return (
    <div className="column-scroll">
      <div className="hint-text" style={{ marginBottom: 8 }}>
        语义段（<code>model</code> / <code>select</code> / <code>where</code> /{' '}
        <code>orderBy</code> / <code>page</code>）决定结果；<code>context</code> 是身份段，
        <code>options</code> 是执行段。<code>queryHash</code> 只覆盖语义段 ——
        换个 purpose 提交同一查询应当命中同一份缓存。
      </div>
      {queryHash ? <div className="verdict ok mono">{queryHash}</div> : null}
      <pre className="json mono">{JSON.stringify(wire, null, 2)}</pre>
      <div className="tiny" style={{ margin: '8px 0 4px' }}>
        参与指纹的那一段（键序已规范化）：
      </div>
      <pre className="json mono">{canonicalJson(semanticSegment(wire))}</pre>
    </div>
  );
}

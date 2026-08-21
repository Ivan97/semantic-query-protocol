import { useState } from 'react';

import type { CompactResponse } from '../../api/types';
import type { Query } from '../../protocol/types';
import { useApp } from '../../state/AppContext';
import { Empty, Section } from '../common/ui';

const SAMPLE =
  'select=city,order_time:day,gmv,gmv@avg&city.op=in&city=北京,上海' +
  '&order_time=2026-08-01..2026-08-21&orderBy=gmv:desc&limit=100' +
  '&tenant=fliggy&actor=user:1&purpose=console';

/**
 * 紧凑形式面板。
 *
 * 展示的核心是两个 `queryHash` 相同：紧凑形式脱糖后与等价的规范形式
 * 产生**同一个指纹**，这是「紧凑 → 规范是确定性全函数」的可见证据，
 * 也是两种绑定发来的同一查询能命中同一份缓存的原因。
 *
 * 两个哈希**都由后端算**：左边来自 `/api/compact`（紧凑那条路），
 * 右边来自把脱糖结果当规范形式提交给 `/api/validate`（规范那条路）。
 * 前端不参与计算 —— 自己补算一遍只能证明前端和自己一致。
 */
export function CompactPanel() {
  const { api, state, dispatch } = useApp();
  const [text, setText] = useState(SAMPLE);
  const [response, setResponse] = useState<CompactResponse | null>(null);
  const [canonicalHash, setCanonicalHash] = useState<string | null>(null);
  const [compactHash, setCompactHash] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const modelName = state.model?.name;

  const run = async () => {
    if (!api || !modelName) return;
    setBusy(true);
    setError(null);
    setResponse(null);
    setCanonicalHash(null);
    setCompactHash(null);
    try {
      const result = await api.compact(modelName, text);
      setResponse(result);
      if (result.query) {
        setCompactHash(result.queryHash ?? null);
        const verdict = await api.validate(result.query);
        setCanonicalHash(verdict.queryHash);
      }
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  const load = (query: Query) => dispatch({ type: 'setQuery', query });

  return (
    <div className="column-scroll">
      <Section
        title="紧凑形式（query string）"
        actions={
          <>
            <button type="button" onClick={() => setText(SAMPLE)}>
              示例
            </button>
            <button type="button" className="primary" disabled={!modelName || busy} onClick={run}>
              {busy ? '脱糖中…' : '脱糖'}
            </button>
          </>
        }
      >
        <textarea
          className="compact-input"
          value={text}
          spellCheck={false}
          onChange={(e) => setText(e.target.value)}
        />
        <div className="tiny" style={{ marginTop: 4 }}>
          它是一条 URL：可分享、可收藏、可在地址栏里直接改 —— 看板链接需要的正是这个。
          OR / NOT / 嵌套 / 自定义别名一律表达不了，碰到就报错，<strong>绝不猜测</strong>。
        </div>
      </Section>

      {error ? <div className="verdict bad">{error}</div> : null}

      {response && !response.ok ? (
        <Section title="violations">
          {response.violations.map((v, i) => (
            <div className="violation-item" key={i}>
              <span className="mono" style={{ color: 'var(--error)' }}>
                {v.code}
              </span>
              <div>{v.message}</div>
              <div className="tiny mono">
                target: {v.target} —— 指向用户实际写的参数名，不是脱糖后的 JSON Pointer
              </div>
            </div>
          ))}
        </Section>
      ) : null}

      {compactHash && canonicalHash ? (
        <Section
          title={
            compactHash === canonicalHash ? 'queryHash 一致 ✓' : 'queryHash 不一致 ✗'
          }
        >
          <div className="hash-compare">
            <div className="hash-box">
              <div className="tiny">紧凑形式脱糖后</div>
              <div className="value">{compactHash}</div>
            </div>
            <div className="hash-box">
              <div className="tiny">作为规范形式重新提交</div>
              <div className="value">{canonicalHash}</div>
            </div>
          </div>
          <div className={`verdict ${compactHash === canonicalHash ? 'ok' : 'bad'}`} style={{ marginTop: 8 }}>
            {compactHash === canonicalHash
              ? '后端两条不同路径各算一次，得到同一个指纹 —— 两种绑定发来的同一查询会命中同一份缓存。指纹只覆盖语义段，context 与 options 不参与。'
              : '指纹不同：脱糖不是确定性全函数，或者 hash 覆盖范围不一致。'}
          </div>
        </Section>
      ) : null}

      {response?.query ? (
        <Section
          title="脱糖后的规范形式"
          actions={
            <button type="button" onClick={() => load(response.query as Query)}>
              载入构建器
            </button>
          }
        >
          <pre className="json mono">{JSON.stringify(response.query, null, 2)}</pre>
        </Section>
      ) : null}

      {!response && !error ? <Empty>点「脱糖」把上面的 query string 转成规范形式。</Empty> : null}
    </div>
  );
}

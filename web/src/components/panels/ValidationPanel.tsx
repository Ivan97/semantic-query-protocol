import type { Violation } from '../../api/types';
import { collectControlPointers, humanize, ownerOf } from '../../protocol/pointer';
import { useApp } from '../../state/AppContext';
import { Empty, Section } from '../common/ui';
import { IncompleteNotice } from './AstPanel';

/**
 * 校验面板。
 *
 * `Validate` 一次返回**全部**违规而不是首个，就是为了「一次改完所有错」。
 * 所以这里不做「只显示第一条」的收纳 —— 那会把协议特意做的事又抹掉。
 * 每一条都能点，点了就把焦点打到对应控件上。
 */
export function ValidationPanel() {
  const { state, violations, warnings, queryHash, validating, validated, incomplete, dispatch } =
    useApp();
  const controls = collectControlPointers(state.query);

  const jump = (violation: Violation) => {
    dispatch({ type: 'setFocus', pointer: ownerOf(violation.target ?? '', controls) });
  };

  if (incomplete.length > 0) return <IncompleteNotice count={incomplete.length} />;

  const valid = validated && violations.length === 0;

  return (
    <div className="column-scroll">
      {/* 没跑过校验 ≠ 通过。空状态要说自己是空的，不能默认画成绿的。 */}
      <div className={`verdict ${!validated ? 'warn' : valid ? 'ok' : 'bad'}`}>
        {validating
          ? '校验中…'
          : !validated
            ? '还没有可校验的查询（select 不得为空）'
            : valid
              ? `校验通过 · ${warnings.length} 条告警`
              : `${violations.length} 条违规`}
        {queryHash ? <span className="mono" style={{ float: 'right' }}>{queryHash}</span> : null}
      </div>

      <Section title={`violations · ${violations.length}`}>
        {violations.length === 0 ? (
          <Empty>没有违规。</Empty>
        ) : (
          violations.map((v, i) => (
            <ViolationItem key={i} violation={v} owner={ownerOf(v.target ?? '', controls)} onClick={() => jump(v)} />
          ))
        )}
      </Section>

      <Section title={`warnings · ${warnings.length}`}>
        {warnings.length === 0 ? (
          <Empty>没有告警。</Empty>
        ) : (
          warnings.map((w, i) => (
            <ViolationItem
              key={i}
              violation={w}
              owner={ownerOf(w.target ?? '', controls)}
              warn
              onClick={() => jump(w)}
            />
          ))
        )}
      </Section>

      <div className="hint-text">
        校验失败是 HTTP <strong>200</strong> —— 它是业务结果不是传输错误，
        而且一次可能有多条违规，状态码承载不了。
      </div>
    </div>
  );
}

function ViolationItem({
  violation,
  owner,
  warn,
  onClick,
}: {
  violation: Violation;
  owner: string;
  warn?: boolean;
  onClick: () => void;
}) {
  return (
    <div className={`violation-item${warn ? ' warn' : ''}`} onClick={onClick} title="点击定位到对应控件">
      <div className="row wrap">
        <span className="mono" style={{ color: warn ? 'var(--warn)' : 'var(--error)' }}>
          {violation.code}
        </span>
        <span className="tiny">{violation.category ?? ''}</span>
      </div>
      <div style={{ marginTop: 2 }}>{violation.message}</div>
      <div className="tiny mono" style={{ marginTop: 2 }}>
        target: {violation.target || '(root)'}
        {owner !== violation.target ? ` → 控件 ${humanize(owner)}` : ''}
      </div>
    </div>
  );
}

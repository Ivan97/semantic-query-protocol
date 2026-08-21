import type { ReactNode } from 'react';

import type { Violation } from '../../api/types';
import type { Incompleteness } from '../../protocol/completeness';
import { humanize } from '../../protocol/pointer';
import { Support } from '../../protocol/types';

export function Section({
  title,
  actions,
  children,
}: {
  title: string;
  actions?: ReactNode;
  children: ReactNode;
}) {
  return (
    <section className="section">
      <header>
        <span>{title}</span>
        <span className="spacer" />
        {actions}
      </header>
      <div className="section-body">{children}</div>
    </section>
  );
}

export function Badge({
  tone,
  children,
  title,
}: {
  tone?: string;
  children: ReactNode;
  title?: string;
}) {
  return (
    <span className={`badge${tone ? ` ${tone}` : ''}`} title={title}>
      {children}
    </span>
  );
}

const SUPPORT_LABEL: Record<Support, string> = {
  [Support.NATIVE]: 'native',
  [Support.EMULATED]: 'emulated',
  [Support.UNSUPPORTED]: 'unsupported',
};

const SUPPORT_HINT: Record<Support, string> = {
  [Support.NATIVE]: '直接下推',
  [Support.EMULATED]: '引擎模拟，语义等价，会回 warning 告知',
  [Support.UNSUPPORTED]: '校验器直接拒绝 CAPABILITY_NOT_SUPPORTED',
};

/** 能力三态。没有第四种「静默降级」，所以也只有三种视觉状态。 */
export function SupportBadge({ support }: { support: Support }) {
  return (
    <Badge tone={support} title={SUPPORT_HINT[support]}>
      {SUPPORT_LABEL[support]}
    </Badge>
  );
}

export function DiagnosticList({
  violations,
  warnings,
  incomplete = [],
}: {
  violations: readonly Violation[];
  warnings: readonly Violation[];
  /** 客户端判定的「没填完」，不是后端回的违规 —— 所以单独一类。 */
  incomplete?: readonly Incompleteness[];
}) {
  if (violations.length === 0 && warnings.length === 0 && incomplete.length === 0) return null;
  return (
    <>
      {incomplete.map((item, i) => (
        <div className="diag error" key={`i${i}`}>
          <span className="code">表单未完成</span>
          {item.message}
          <span className="target">{item.key}</span>
        </div>
      ))}
      {violations.map((v, i) => (
        <div className="diag error" key={`e${i}`}>
          <span className="code">{v.code}</span>
          {v.message}
          <span className="target">{humanize(v.target)}</span>
        </div>
      ))}
      {warnings.map((w, i) => (
        <div className="diag warn" key={`w${i}`}>
          <span className="code">{w.code}</span>
          {w.message}
          <span className="target">{humanize(w.target)}</span>
        </div>
      ))}
    </>
  );
}

/**
 * 控件外壳：把落在这个指针上的违规画成红框并就近显示消息。
 * `target` 是 JSON Pointer —— 定位到控件，而不是在角落弹一句话。
 */
export function ControlShell({
  violations,
  warnings,
  incomplete = [],
  focused,
  onFocus,
  children,
}: {
  violations: readonly Violation[];
  warnings: readonly Violation[];
  incomplete?: readonly Incompleteness[];
  focused: boolean;
  onFocus?: () => void;
  children: ReactNode;
}) {
  const classes = ['control'];
  if (violations.length > 0 || incomplete.length > 0) classes.push('has-error');
  else if (warnings.length > 0) classes.push('has-warn');
  if (focused) classes.push('focused');

  return (
    <div className={classes.join(' ')} onClick={onFocus}>
      {children}
      <DiagnosticList violations={violations} warnings={warnings} incomplete={incomplete} />
    </div>
  );
}

export function Empty({ children }: { children: ReactNode }) {
  return <div className="empty">{children}</div>;
}

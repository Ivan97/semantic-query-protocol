import { useState } from 'react';

import type { AstNode } from '../../api/types';
import { Clause } from '../../api/types';
import { Badge } from '../common/ui';

/**
 * AST 树的渲染。AST 面板与 SQL 预览的 `hardenedAst` 共用它 —— 契约说两者
 * 「同一种树形结构」，那前端就该只写一次。
 *
 * `onSelect` 是可选的：只有当这棵树的 pointer 与请求的坐标系一致时才接上去。
 * `hardenedAst` **不一致**（注入把原来的 where 往下推了一层），所以那边不传。
 */
export function AstTree({
  root,
  onSelect,
  focusedPointer,
  injected,
}: {
  root: AstNode;
  onSelect?: (pointer: string) => void;
  focusedPointer?: string | null;
  /** 需要标成「注入」的节点标签集合。 */
  injected?: ReadonlySet<string>;
}) {
  return (
    <TreeNode
      node={root}
      depth={0}
      {...(onSelect ? { onSelect } : {})}
      focusedPointer={focusedPointer ?? null}
      injected={injected ?? EMPTY}
    />
  );
}

const EMPTY: ReadonlySet<string> = new Set();

function TreeNode({
  node,
  depth,
  onSelect,
  focusedPointer,
  injected,
}: {
  node: AstNode;
  depth: number;
  onSelect?: (pointer: string) => void;
  focusedPointer: string | null;
  injected: ReadonlySet<string>;
}) {
  const [open, setOpen] = useState(depth < 3);
  const children = node.children ?? [];
  const focused = focusedPointer !== null && focusedPointer === node.pointer;
  const isInjected = injected.has(node.label);

  const clauseClass =
    node.clause === Clause.WHERE
      ? ' clause-where'
      : node.clause === Clause.HAVING
        ? ' clause-having'
        : '';

  return (
    <div className="ast-node">
      <div
        className={`ast-row${clauseClass}${focused ? ' focused' : ''}${isInjected ? ' injected' : ''}`}
        onClick={onSelect ? () => onSelect(node.pointer) : undefined}
        style={onSelect ? undefined : { cursor: 'default' }}
        title={node.pointer || '(root)'}
      >
        {children.length > 0 ? (
          <button
            type="button"
            className="twisty"
            onClick={(e) => {
              e.stopPropagation();
              setOpen((v) => !v);
            }}
          >
            {open ? '▾' : '▸'}
          </button>
        ) : (
          <span className="twisty">·</span>
        )}
        <span className="node-kind">{node.node}</span>
        <span>{node.label}</span>
        {isInjected ? (
          <Badge tone="warn" title="请求里没有这个节点 —— 它是模型声明的行级安全谓词">
            注入
          </Badge>
        ) : null}
        {node.clause ? (
          <Badge tone={node.clause === Clause.HAVING ? 'having' : 'where'}>{node.clause}</Badge>
        ) : null}
        {node.fieldKind ? <Badge tone="dim">{node.fieldKind}</Badge> : null}
        {node.valueType ? <Badge tone="dim">{node.valueType}</Badge> : null}
      </div>

      {open && children.length > 0 ? (
        <div className="ast-children">
          {children.map((child, i) => (
            <TreeNode
              key={`${child.pointer}-${i}`}
              node={child}
              depth={depth + 1}
              {...(onSelect ? { onSelect } : {})}
              focusedPointer={focusedPointer}
              injected={injected}
            />
          ))}
        </div>
      ) : null}
    </div>
  );
}

/** 收集一棵树里出现过的所有 label，用于找出 hardenedAst 里多出来的节点。 */
export function labelsOf(node: AstNode | null): Set<string> {
  const out = new Set<string>();
  const walk = (n: AstNode) => {
    out.add(n.label);
    (n.children ?? []).forEach(walk);
  };
  if (node) walk(node);
  return out;
}

/**
 * `hardenedAst` 里出现、但请求的 AST 里没有的叶子标签 —— 就是被注入的谓词。
 * 只看叶子：注入会让父节点的「AND · N 项」计数变化，那不是新增的语义。
 */
export function injectedLabels(request: AstNode | null, hardened: AstNode | null): Set<string> {
  const known = labelsOf(request);
  const out = new Set<string>();
  const walk = (n: AstNode) => {
    const children = n.children ?? [];
    if (children.length === 0 && n.field && !known.has(n.label)) out.add(n.label);
    children.forEach(walk);
  };
  if (hardened) walk(hardened);
  return out;
}

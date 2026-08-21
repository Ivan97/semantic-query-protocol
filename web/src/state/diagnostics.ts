/**
 * 违规 → 控件的定位。整个控制台只有这一套机制：
 * 校验面板高亮控件、AST 节点反查控件，走的是同一个索引。
 */

import { collectControlPointers, ownerOf } from '../protocol/pointer';
import type { Query } from '../protocol/types';
import type { Violation } from '../api/types';

export interface DiagnosticIndex {
  /** 控件指针 → 落在它身上的违规。 */
  violations: Map<string, Violation[]>;
  warnings: Map<string, Violation[]>;
}

export const EMPTY_INDEX: DiagnosticIndex = { violations: new Map(), warnings: new Map() };

export function buildIndex(
  query: Query,
  violations: readonly Violation[],
  warnings: readonly Violation[],
): DiagnosticIndex {
  const controls = collectControlPointers(query);
  return {
    violations: groupByOwner(violations, controls),
    warnings: groupByOwner(warnings, controls),
  };
}

function groupByOwner(items: readonly Violation[], controls: readonly string[]) {
  const out = new Map<string, Violation[]>();
  for (const item of items) {
    const owner = ownerOf(item.target ?? '', controls);
    const bucket = out.get(owner);
    if (bucket) bucket.push(item);
    else out.set(owner, [item]);
  }
  return out;
}

export function severityOf(index: DiagnosticIndex, pointer: string): 'error' | 'warn' | null {
  if ((index.violations.get(pointer)?.length ?? 0) > 0) return 'error';
  if ((index.warnings.get(pointer)?.length ?? 0) > 0) return 'warn';
  return null;
}

/**
 * 「表单还没填完」的判定。
 *
 * 这是一个**纯客户端**的状态，不是协议状态。区别很重要：
 *
 *   `"upper": null`   我明确不设上界   —— 合法查询，发出去
 *   没有 `upper` 这个键  我还没决定       —— 表单未完成，**不发**
 *
 * schema 把 `lower` / `upper` 写成 `required`，就是为了让第二种情况被拒。
 * 但「被后端拒」和「界面根本不让你提交」是两回事：控制台明知道请求不合法
 * 还发出去，那不叫「让协议挡住」，那叫自己往外送垃圾。所以这里在客户端
 * 先挡一道，并在控件上说明差别。
 */

import { join, ROOT } from './pointer';
import type { Between, Predicate, Query } from './types';
import { FieldKind, PredicateType } from './types';

export interface Incompleteness {
  /** 控件指针。 */
  pointer: string;
  /** 具体哪个键没填。 */
  key: 'lower' | 'upper';
  message: string;
}

export function findIncomplete(query: Query): Incompleteness[] {
  const out: Incompleteness[] = [];

  query.select.forEach((projection, i) => {
    if (projection.kind === FieldKind.MEASURE && projection.where) {
      walk(projection.where, join(ROOT, 'select', i, 'where'), out);
    }
  });
  if (query.where) walk(query.where, join(ROOT, 'where'), out);

  return out;
}

function walk(node: Predicate, at: string, out: Incompleteness[]): void {
  if (node.type === PredicateType.AND || node.type === PredicateType.OR) {
    node.operands.forEach((child, i) => walk(child, join(at, 'operands', i), out));
    return;
  }
  if (node.type === PredicateType.NOT) {
    walk(node.operand, join(at, 'operand'), out);
    return;
  }
  if (node.type !== PredicateType.BETWEEN) return;

  for (const key of ['lower', 'upper'] as const) {
    if (boundState(node, key) === BoundState.MISSING) {
      out.push({
        pointer: at,
        key,
        message:
          `区间的 ${key} 还没决定。「不限制」请选「显式无界 (null)」—— ` +
          `键缺失会被 schema 拒（BETWEEN_BOUND_MISSING），它表达的是「可能忘了传」，` +
          `不是「明确不限制」。`,
      });
    }
  }
}

/** 边界的三种状态。两种合法，一种是未完成的表单。 */
export const BoundState = {
  VALUE: 'value',
  UNBOUNDED: 'unbounded',
  MISSING: 'missing',
} as const;
export type BoundState = (typeof BoundState)[keyof typeof BoundState];

export function boundState(node: Between, side: 'lower' | 'upper'): BoundState {
  // 类型上 lower/upper 是必填的（schema 也这么写），所以「键不存在」这个状态
  // 只能通过 Partial 视角看见 —— 那正是它非法的原因。
  const value = (node as Partial<Between>)[side];
  if (value === undefined) return BoundState.MISSING;
  return value === null ? BoundState.UNBOUNDED : BoundState.VALUE;
}

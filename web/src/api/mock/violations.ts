/** 校验器两个文件共用的记账工具与判定。 */

import type { Capability, ModelSpec, Predicate } from '../../protocol/types';
import { PredicateType, Support } from '../../protocol/types';
import type { Violation } from '../types';

/**
 * 后端实测返回的 category 就是这个值（不是契约 §4 写的 structural / semantic）。
 * mock 跟着后端走，前端也不靠它分趟。
 */
export const MOCK_CATEGORY = 'INVALID_REQUEST';

export interface Ctx {
  model: ModelSpec;
  out: Violation[];
}

export function add(ctx: Ctx, code: string, message: string, target: string): void {
  ctx.out.push({ code, category: MOCK_CATEGORY, message, target, retryable: false });
}

/** 能力检查。engine 缺省 → 整体关闭；一旦声明，未列出的能力 = unsupported。 */
export function capability(ctx: Ctx, name: Capability, target: string): void {
  const engine = ctx.model.engine;
  if (!engine) return;
  const support = engine.capabilities[name] ?? Support.UNSUPPORTED;
  if (support === Support.UNSUPPORTED) {
    add(ctx, 'CAPABILITY_NOT_SUPPORTED', `引擎 ${engine.family} 不支持 ${name}。`, target);
  }
}

/** 能裁剪分区的运算符。ne / notIn / isNull / like 都不算 —— 它们不缩小扫描范围。 */
export const PRUNING_OPS = new Set<string>(['eq', 'in', 'between', 'gt', 'gte', 'lt', 'lte']);

/**
 * 分区裁剪的覆盖判定，递归规则见 docs/dialect.md#physical：
 *   AND —— 任一子句覆盖即覆盖
 *   OR  —— 所有子句都覆盖才覆盖（只有一半带分区谓词，另一半仍要全扫）
 *   NOT —— 一律不覆盖，取反不缩小范围
 */
export function covers(node: Predicate | undefined, field: string): boolean {
  if (!node) return false;
  if (node.type === PredicateType.AND) return node.operands.some((c) => covers(c, field));
  if (node.type === PredicateType.OR) {
    return node.operands.length > 0 && node.operands.every((c) => covers(c, field));
  }
  if (node.type === PredicateType.NOT) return false;
  const leaf = node as { field?: string };
  return leaf.field === field && PRUNING_OPS.has(node.type);
}

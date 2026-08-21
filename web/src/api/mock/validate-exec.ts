/**
 * 语义趟里跟「执行」有关的那几段：orderBy / page / options / hints / 分区裁剪，
 * 外加 emulated 能力的告警趟。
 *
 * 与 validate.ts 分开只是为了两个文件都保持可读 —— 它们跑在同一趟里。
 */

import { join, ROOT } from '../../protocol/pointer';
import { aliasOf } from '../../protocol/mutate';
import type { Capability, ModelSpec, Query } from '../../protocol/types';
import { Support } from '../../protocol/types';
import type { Violation } from '../types';
import { add, capability, covers, PRUNING_OPS, type Ctx } from './violations';

export function checkOrderBy(ctx: Ctx, query: Query): void {
  const aliases = query.select.map(aliasOf);
  (query.orderBy ?? []).forEach((term, i) => {
    const at = join(ROOT, 'orderBy', i);
    if (!aliases.includes(term.ref)) {
      add(
        ctx,
        'ORDER_BY_REF_UNKNOWN',
        `orderBy 引用了不存在的输出列 "${term.ref}"。`,
        join(at, 'ref'),
      );
    }
    if (term.nulls) capability(ctx, 'nullsOrdering', join(at, 'nulls'));
  });
}

export function checkPage(ctx: Ctx, query: Query): void {
  const max = ctx.model.limits?.maxSize;
  const limit = query.page?.limit;
  if (typeof max === 'number' && typeof limit === 'number' && limit > max) {
    add(ctx, 'LIMIT_EXCEEDS_MAX', `limit=${limit} 超过模型上限 ${max}。`, join(ROOT, 'page', 'limit'));
  }
  if (query.page?.cursor) capability(ctx, 'cursorPagination', join(ROOT, 'page', 'cursor'));
}

export function checkOptions(ctx: Ctx, query: Query): void {
  const ceiling = ctx.model.limits?.timeoutMs;
  const timeout = query.options?.timeoutMs;
  if (typeof ceiling === 'number' && typeof timeout === 'number' && timeout > ceiling) {
    add(
      ctx,
      'OPTIONS_EXCEED_CEILING',
      `timeoutMs=${timeout} 超过模型上限 ${ceiling} —— 执行段只能收窄，不能放宽。`,
      join(ROOT, 'options', 'timeoutMs'),
    );
  }

  const hints = query.options?.hints ?? {};
  // 模型没有引擎画像时，任何 hint 都是未声明的 —— 比能力检查更严格。
  const declared = ctx.model.engine?.hints ?? [];
  for (const [name, value] of Object.entries(hints)) {
    const at = join(ROOT, 'options', 'hints', name);
    const spec = declared.find((h) => h.name === name);
    if (!spec) {
      add(ctx, 'HINT_NOT_DECLARED', `hint "${name}" 未在引擎画像里声明。`, at);
      continue;
    }
    const actual =
      typeof value === 'number' ? 'int' : typeof value === 'boolean' ? 'bool' : 'string';
    if (actual !== spec.type) {
      add(ctx, 'HINT_TYPE_MISMATCH', `hint "${name}" 声明为 ${spec.type}，实际是 ${actual}。`, at);
      continue;
    }
    if (spec.type === 'int' && typeof value === 'number') {
      const low = spec.min !== undefined && value < spec.min;
      const high = spec.max !== undefined && value > spec.max;
      if (low || high) {
        add(
          ctx,
          'HINT_OUT_OF_RANGE',
          `hint "${name}" 取值范围是 [${spec.min}, ${spec.max}]，实际 ${value}。`,
          at,
        );
      }
    }
    if (spec.type === 'string' && spec.values && !spec.values.includes(String(value))) {
      add(ctx, 'HINT_OUT_OF_RANGE', `hint "${name}" 只接受 [${spec.values.join(', ')}]。`, at);
    }
  }
}

export function checkPartition(ctx: Ctx, query: Query): void {
  // 只认语义字段名 —— 物理列名与日期格式不在响应里，也不该在这里。
  for (const field of ctx.model.partitionFilterRequired ?? []) {
    if (!covers(query.where, field)) {
      add(
        ctx,
        'PARTITION_FILTER_REQUIRED',
        `模型 "${ctx.model.name}" 要求对分区字段 "${field}" 有裁剪条件。` +
          `可用运算符：[${[...PRUNING_OPS].sort().join(', ')}]。`,
        join(ROOT, 'where'),
      );
    }
  }
}

/** 告警趟。emulated 能力必须回 warning 告知，不能静默。 */
export function warningsFor(query: Query, model: ModelSpec): Violation[] {
  const out: Violation[] = [];
  const engine = model.engine;
  if (!engine) return out;

  const emulated = (name: Capability, target: string) => {
    if (engine.capabilities[name] === Support.EMULATED) {
      out.push({
        code: 'CAPABILITY_EMULATED',
        message: `${name} 由 ${engine.family} 模拟实现（语义等价）。`,
        target,
      });
    }
  };

  (query.orderBy ?? []).forEach((term, i) => {
    if (term.nulls) emulated('nullsOrdering', join(ROOT, 'orderBy', i, 'nulls'));
  });

  return out;
}

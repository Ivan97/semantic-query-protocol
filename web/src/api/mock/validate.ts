/**
 * mock 校验器 —— 两趟，结构趟报错就不跑语义趟。
 *
 * 它**不是** Java/Python 校验器的等价物，也不打算是：那两个有 129 条一致性
 * 用例守着。这里只覆盖控制台能造出来的违规，目的是让「一次改完所有错」
 * 与「target 定位到控件」这两件事在没有后端时也能演示。
 *
 * 执行段（orderBy / page / options / 分区）在 validate-exec.ts，跑在同一趟里。
 */

import { typeCompatible } from '../../protocol/literal';
import { join, ROOT } from '../../protocol/pointer';
import { aliasOf } from '../../protocol/mutate';
import type { FieldSpec, Literal, ModelSpec, Predicate, Query } from '../../protocol/types';
import { FieldKind, PredicateType } from '../../protocol/types';
import { fieldOf } from './models';
import type { Violation } from '../types';
import { checkOptions, checkOrderBy, checkPage, checkPartition } from './validate-exec';
import { add, capability, MOCK_CATEGORY, type Ctx } from './violations';

export { covers } from './violations';
export { warningsFor } from './validate-exec';

// ---------------------------------------------------------------- 结构趟

export function structuralPass(query: Query): Violation[] {
  const out: Violation[] = [];
  const push = (code: string, message: string, target: string) =>
    out.push({ code, category: MOCK_CATEGORY, message, target, retryable: false });

  if (!Array.isArray(query.select) || query.select.length === 0) {
    push('SELECT_EMPTY', 'select 不得为空 —— 一个投影就是一个输出列。', join(ROOT, 'select'));
  }

  const walk = (node: Predicate, at: string): void => {
    if (!node || typeof node.type !== 'string') {
      push('PREDICATE_TYPE_MISSING', '谓词缺少 type。', at);
      return;
    }
    if (node.type === PredicateType.AND || node.type === PredicateType.OR) {
      node.operands.forEach((child, i) => walk(child, join(at, 'operands', i)));
      return;
    }
    if (node.type === PredicateType.NOT) {
      if (!node.operand) push('NOT_MISSING_OPERAND', 'not 缺少 operand。', at);
      else walk(node.operand, join(at, 'operand'));
      return;
    }
    if (node.type === PredicateType.BETWEEN) {
      // 键缺失 ≠ 显式无界。null 是合法的（显式无界），undefined 不是。
      if (!('lower' in node) || node.lower === undefined) {
        push(
          'BETWEEN_BOUND_MISSING',
          'between 缺少 lower 键。显式无界要写 null，键缺失是错误。',
          join(at, 'lower'),
        );
      }
      if (!('upper' in node) || node.upper === undefined) {
        push('BETWEEN_BOUND_MISSING', 'between 缺少 upper 键。', join(at, 'upper'));
      }
    }
  };

  if (query.where) walk(query.where, join(ROOT, 'where'));
  query.select.forEach((p, i) => {
    if (p.kind === FieldKind.MEASURE && p.where) walk(p.where, join(ROOT, 'select', i, 'where'));
  });

  return out;
}

// ---------------------------------------------------------------- 语义趟

export function semanticPass(query: Query, model: ModelSpec): Violation[] {
  const ctx: Ctx = { model, out: [] };

  checkContext(ctx, query);
  checkSelect(ctx, query);
  if (query.where) checkPredicate(ctx, query.where, join(ROOT, 'where'));
  checkOrderBy(ctx, query);
  checkPage(ctx, query);
  checkOptions(ctx, query);
  checkPartition(ctx, query);

  return ctx.out;
}

function checkContext(ctx: Ctx, query: Query): void {
  for (const key of ['tenant', 'actor', 'purpose'] as const) {
    const value = query.context?.[key];
    if (!value || value.trim() === '') {
      add(
        ctx,
        'CONTEXT_REQUIRED',
        `context.${key} 必填 —— 成本可归集是硬要求，不是可选项。`,
        join(ROOT, 'context', key),
      );
    }
  }
}

function checkSelect(ctx: Ctx, query: Query): void {
  const seen = new Set<string>();

  query.select.forEach((projection, i) => {
    const at = join(ROOT, 'select', i);
    const name = projection.kind === FieldKind.MEASURE ? projection.measure : projection.field;
    const key = projection.kind === FieldKind.MEASURE ? 'measure' : 'field';
    const spec = fieldOf(ctx.model, name);

    if (!spec) {
      add(ctx, 'FIELD_NOT_FOUND', `模型里没有字段 "${name}"。`, join(at, key));
      return;
    }
    if (!spec.selectable) {
      add(ctx, 'FIELD_NOT_SELECTABLE', `字段 "${name}" 声明为不可选。`, join(at, key));
    }
    if (spec.kind !== projection.kind) {
      add(
        ctx,
        'KIND_MISMATCH',
        `"${name}" 是 ${spec.kind}，不能作为 ${projection.kind} 投影。`,
        join(at, 'kind'),
      );
    }

    if (projection.kind === FieldKind.MEASURE) {
      const agg = projection.agg;
      if (agg && !(spec.allowedAggs ?? []).includes(agg)) {
        add(
          ctx,
          'AGG_NOT_ALLOWED',
          `字段 "${name}" 不允许聚合 "${agg}"。允许：[${(spec.allowedAggs ?? []).join(', ')}]。`,
          join(at, 'agg'),
        );
      }
      if (projection.scope === 'all') {
        capability(ctx, 'scopeAll', join(at, 'scope'));
      }
      if (projection.compare) {
        capability(ctx, 'comparePeriod', join(at, 'compare'));
      }
      if (projection.where) {
        capability(ctx, 'filteredMeasure', join(at, 'where'));
        checkPredicate(ctx, projection.where, join(at, 'where'));
      }
    } else {
      if (projection.granularity && !spec.temporal) {
        add(
          ctx,
          'GRANULARITY_ON_NON_TEMPORAL',
          `字段 "${name}" 不是时间维度，不能设置 granularity。`,
          join(at, 'granularity'),
        );
      }
      if (projection.datePart && !spec.temporal) {
        add(
          ctx,
          'DATE_PART_ON_NON_TEMPORAL',
          `字段 "${name}" 不是时间维度，不能抽取时间分量。`,
          join(at, 'datePart'),
        );
      }
      // hourOfDay 打在没有时分的字段上：每一行都会落进 0 点那个桶，
      // 图画得出来、全部堆在第一根柱子上，没有任何东西提示这个字段不带时分
      if (projection.datePart === 'hourOfDay' && spec.temporal && spec.type !== 'timestamp') {
        add(
          ctx,
          'DATE_PART_REQUIRES_TIMESTAMP',
          `字段 "${name}" 声明的是 ${spec.type}，没有时分，抽不出小时。`,
          join(at, 'datePart'),
        );
      }
      if (projection.datePart && projection.granularity) {
        add(
          ctx,
          'DATE_PART_WITH_GRANULARITY',
          'granularity 与 datePart 互斥：前者截断（保留年份，返回 date），'
            + '后者抽取（丢掉年份，返回 int）。',
          join(at, 'datePart'),
        );
      }
      if (projection.fill) capability(ctx, 'timeFill', join(at, 'fill'));
    }

    // 刻意不经 aliasOf：它对空串走 falsy 分支、悄悄换成字段名，
    // 而协议侧的读取器是原样保留空串的。照 aliasOf 判就会漏掉这一条
    if (projection.as === '') {
      add(
        ctx,
        'ALIAS_EMPTY',
        '输出别名是空串。省略 as 会继承字段名；显式的空别名不是名字 —— '
          + 'MySQL 会给出一个无名列，Postgres 直接报错。',
        join(at, 'as'),
      );
    }
    const alias = aliasOf(projection);
    if (seen.has(alias)) {
      add(ctx, 'DUPLICATE_ALIAS', `别名 "${alias}" 重复。`, join(at, 'as'));
    }
    seen.add(alias);
  });
}

function checkPredicate(ctx: Ctx, node: Predicate, at: string): void {
  if (node.type === PredicateType.AND || node.type === PredicateType.OR) {
    if (node.type === PredicateType.OR) capability(ctx, 'orPredicate', join(at, 'type'));
    node.operands.forEach((child, i) => checkPredicate(ctx, child, join(at, 'operands', i)));
    return;
  }
  if (node.type === PredicateType.NOT) {
    capability(ctx, 'notPredicate', join(at, 'type'));
    checkPredicate(ctx, node.operand, join(at, 'operand'));
    return;
  }

  const leaf = node as Extract<Predicate, { field: string }>;
  const spec = fieldOf(ctx.model, leaf.field);
  if (!spec) {
    add(ctx, 'FIELD_NOT_FOUND', `模型里没有字段 "${leaf.field}"。`, join(at, 'field'));
    return;
  }
  if (!spec.filterable) {
    add(ctx, 'FIELD_NOT_FILTERABLE', `字段 "${spec.name}" 声明为不可筛选。`, join(at, 'field'));
    return;
  }
  if (!spec.allowedOps.includes(node.type)) {
    add(
      ctx,
      'OP_NOT_ALLOWED_ON_FIELD',
      `字段 "${spec.name}" 不允许运算符 "${node.type}"。允许：[${spec.allowedOps.join(', ')}]。`,
      join(at, 'type'),
    );
    return;
  }

  checkLeafShape(ctx, node, spec, at);
}

function checkLeafShape(ctx: Ctx, node: Predicate, spec: FieldSpec, at: string): void {
  switch (node.type) {
    case PredicateType.EQ:
    case PredicateType.NE:
    case PredicateType.GT:
    case PredicateType.GTE:
    case PredicateType.LT:
    case PredicateType.LTE:
      checkLiteral(ctx, node.value, spec, join(at, 'value'));
      break;

    case PredicateType.IN:
    case PredicateType.NOT_IN:
      if (node.values.length === 0) {
        add(ctx, 'IN_LIST_EMPTY', 'in / notIn 的值列表不得为空。', join(at, 'values'));
      }
      node.values.forEach((lit, i) => checkLiteral(ctx, lit, spec, join(at, 'values', i)));
      break;

    case PredicateType.BETWEEN:
      if (node.lower === null && node.upper === null) {
        add(ctx, 'BETWEEN_BOTH_UNBOUNDED', '两侧都无界不是一个条件。', at);
      }
      if (node.lower) checkLiteral(ctx, node.lower, spec, join(at, 'lower'));
      if (node.upper) checkLiteral(ctx, node.upper, spec, join(at, 'upper'));
      break;

    case PredicateType.LIKE:
      if (!node.escape) {
        add(
          ctx,
          'LIKE_ESCAPE_REQUIRED',
          'like 必须显式声明 escape —— 否则用户输入里的 % 会静默变成通配符。',
          join(at, 'escape'),
        );
      }
      if (node.ignoreCase) capability(ctx, 'caseInsensitiveMatch', join(at, 'ignoreCase'));
      break;

    case PredicateType.STARTS_WITH:
    case PredicateType.ENDS_WITH:
      if (node.ignoreCase) capability(ctx, 'caseInsensitiveMatch', join(at, 'ignoreCase'));
      break;

    case PredicateType.IS_NULL:
    case PredicateType.IS_NOT_NULL:
      break;

    default: {
      // `x:` 扩展：元数与值类型必须由模型的 operators 声明。
      const declared = (ctx.model.operators ?? []).find((op) => op.name === node.type);
      if (!declared) {
        add(
          ctx,
          'EXTENSION_OP_UNDECLARED',
          `扩展运算符 "${node.type}" 未在模型的 operators 里声明。`,
          join(at, 'type'),
        );
        break;
      }
      const args = (node as { args?: Literal[] }).args ?? [];
      if (args.length !== declared.arity) {
        add(
          ctx,
          'EXTENSION_ARITY_MISMATCH',
          `"${node.type}" 声明元数为 ${declared.arity}，实际给了 ${args.length} 个。`,
          join(at, 'args'),
        );
      }
    }
  }
}

function checkLiteral(ctx: Ctx, lit: Literal, spec: FieldSpec, at: string): void {
  if (lit.t === 'relative' && !lit.tz) {
    add(
      ctx,
      'RELATIVE_TZ_REQUIRED',
      '相对时间必须带 tz —— 跨时区的「昨天」是不同的一天。',
      join(at, 'tz'),
    );
    return;
  }
  if (!typeCompatible(spec.type, lit)) {
    add(
      ctx,
      'VALUE_TYPE_MISMATCH',
      `字段 "${spec.name}" 是 ${spec.type}，字面量却是 ${lit.t}。`,
      at,
    );
  }
}

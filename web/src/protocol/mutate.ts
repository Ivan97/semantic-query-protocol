/**
 * 查询的不可变更新。全部返回新对象，不原地改 —— 一处旧引用被别的面板读到
 * 就会出现「看着是这个查询、算出来是另一个」的幽灵。
 */

import { join, ROOT, segments } from './pointer';
import type {
  Agg,
  Between,
  ExtensionOpName,
  FieldSpec,
  Literal,
  Predicate,
  Projection,
  Query,
} from './types';
import { FieldKind, PredicateType } from './types';

// ---------------------------------------------------------------- 谓词树

/** 把绝对指针拆成「谓词树的根」+「树内相对路径」。 */
export function splitPredicatePointer(pointer: string): { base: string; rel: string[] } | null {
  const segs = segments(pointer);
  if (segs[0] === 'where') return { base: join(ROOT, 'where'), rel: segs.slice(1) };
  if (segs[0] === 'select' && segs[2] === 'where') {
    return { base: join(ROOT, 'select', segs[1] ?? '', 'where'), rel: segs.slice(3) };
  }
  return null;
}

type PredicateUpdater = (node: Predicate | undefined) => Predicate | undefined;

/** 沿相对路径下钻并替换。返回 undefined 表示该节点被删除。 */
export function updatePredicateTree(
  node: Predicate | undefined,
  rel: string[],
  updater: PredicateUpdater,
): Predicate | undefined {
  if (rel.length === 0) return updater(node);
  if (!node) return node;

  if ((node.type === PredicateType.AND || node.type === PredicateType.OR) && rel[0] === 'operands') {
    const index = Number(rel[1]);
    const next = updatePredicateTree(node.operands[index], rel.slice(2), updater);
    const operands =
      next === undefined
        ? node.operands.filter((_, i) => i !== index)
        : node.operands.map((child, i) => (i === index ? next : child));
    return { ...node, operands };
  }

  if (node.type === PredicateType.NOT && rel[0] === 'operand') {
    const next = updatePredicateTree(node.operand, rel.slice(1), updater);
    // NOT 少了操作数就不是一个合法节点了，整枝删掉而不是留个空壳。
    return next === undefined ? undefined : { ...node, operand: next };
  }

  return node;
}

/** 在 query 上按绝对指针更新谓词树。 */
export function withPredicateAt(
  query: Query,
  pointer: string,
  updater: PredicateUpdater,
): Query {
  const split = splitPredicatePointer(pointer);
  if (!split) return query;

  if (split.base === join(ROOT, 'where')) {
    const where = updatePredicateTree(query.where, split.rel, updater);
    const next: Query = { ...query };
    if (where) next.where = where;
    else delete next.where;
    return next;
  }

  const index = Number(segments(split.base)[1]);
  return {
    ...query,
    select: query.select.map((projection, i) => {
      if (i !== index || projection.kind !== FieldKind.MEASURE) return projection;
      const where = updatePredicateTree(projection.where, split.rel, updater);
      const copy = { ...projection };
      if (where) copy.where = where;
      else delete copy.where;
      return copy;
    }),
  };
}

// ---------------------------------------------------------------- 谓词构造

/**
 * 按字段与运算符造一个叶子节点。
 * 运算符必须来自 `field.allowedOps` —— 调用方保证，这里不再兜底：
 * 兜底会让「渲染了不该渲染的运算符」这类 bug 悄悄消失。
 */
export function makeLeaf(field: FieldSpec, op: string, value: Literal): Predicate {
  switch (op) {
    case PredicateType.IN:
    case PredicateType.NOT_IN:
      return { type: op, field: field.name, values: [value] };
    case PredicateType.BETWEEN:
      // 上界**刻意不给默认值** —— 替用户默认成 null（不限制）就等于替他做了
      // 一个他没做过的决定，而那正是「过滤没生效但结果看着正常」的来源。
      // 未设置是一个未完成的表单状态，控制台不会把它提交出去。
      return omitBound(
        {
          type: PredicateType.BETWEEN,
          field: field.name,
          lower: value,
          upper: null,
          lowerInclusive: true,
          upperInclusive: false,
        },
        'upper',
      );
    case PredicateType.IS_NULL:
    case PredicateType.IS_NOT_NULL:
      return { type: op, field: field.name };
    case PredicateType.LIKE:
      return { type: op, field: field.name, pattern: '', escape: '\\' };
    case PredicateType.STARTS_WITH:
    case PredicateType.ENDS_WITH:
      return { type: op, field: field.name, pattern: '' };
    case PredicateType.EQ:
    case PredicateType.NE:
    case PredicateType.GT:
    case PredicateType.GTE:
    case PredicateType.LT:
    case PredicateType.LTE:
      return { type: op, field: field.name, value };
    default:
      // `x:` 扩展运算符。运算符名的合法性由校验器判定（EXTENSION_OP_UNDECLARED），
      // 这里只负责造出形状。
      return { type: op as ExtensionOpName, field: field.name, args: [value] };
  }
}

/**
 * 把一个边界键**整个删掉**，造出「键缺失」那个状态。
 *
 * 这是刻意提供的：协议里键缺失 ≠ 显式无界，UI 必须能表达出两者的区别，
 * 否则用户永远看不到 `BETWEEN_BOUND_MISSING` 长什么样。产出的查询是非法的，
 * 这正是要演示的东西。
 */
export function omitBound(node: Between, side: 'lower' | 'upper'): Between {
  const copy: Partial<Between> = { ...node };
  delete copy[side];
  return copy as Between;
}

/**
 * 新加筛选条件时用哪个运算符。
 *
 * **不取 `allowedOps[0]`** —— 那个列表是排序输出的，取第一个等于让默认值
 * 跟着字母表走（`order_time` 会默认成 `between`）。按「最简单的先来」挑一个，
 * 挑不到再退回第一个。
 */
const OP_PREFERENCE = ['eq', 'in', 'gte', 'gt', 'lte', 'lt', 'startsWith', 'like', 'between'];

export function preferredOp(field: FieldSpec): string | undefined {
  for (const op of OP_PREFERENCE) {
    if (field.allowedOps.includes(op)) return op;
  }
  return field.allowedOps[0];
}

export function makeGroup(type: 'and' | 'or'): Predicate {
  // 空 operands 有定义：and → 恒真，or → 恒假。客户端拼条件时不必特判空集合。
  return { type, operands: [] };
}

// ---------------------------------------------------------------- 投影

export function defaultAlias(
  field: FieldSpec,
  agg: Agg | undefined,
  taken: readonly string[],
): string {
  const base =
    field.kind === FieldKind.MEASURE && agg && agg !== field.defaultAgg
      ? `${field.name}_${agg}`
      : field.name;
  if (!taken.includes(base)) return base;
  let n = 2;
  while (taken.includes(`${base}_${n}`)) n += 1;
  return `${base}_${n}`;
}

export function makeProjection(field: FieldSpec, taken: readonly string[]): Projection {
  if (field.kind === FieldKind.MEASURE) {
    const agg = field.defaultAgg ?? field.allowedAggs?.[0];
    const projection: Projection = {
      kind: FieldKind.MEASURE,
      measure: field.name,
      as: defaultAlias(field, agg, taken),
    };
    if (agg) projection.agg = agg;
    return projection;
  }
  const projection: Projection = {
    kind: FieldKind.DIMENSION,
    field: field.name,
    as: defaultAlias(field, undefined, taken),
  };
  if (field.temporal) projection.granularity = 'day';
  return projection;
}

export function aliasOf(projection: Projection): string {
  if (projection.as) return projection.as;
  return projection.kind === FieldKind.MEASURE ? projection.measure : projection.field;
}

export function fieldNameOf(projection: Projection): string {
  return projection.kind === FieldKind.MEASURE ? projection.measure : projection.field;
}

// ---------------------------------------------------------------- 数组编辑

export function replaceAt<T>(list: readonly T[], index: number, value: T): T[] {
  return list.map((item, i) => (i === index ? value : item));
}

export function removeAt<T>(list: readonly T[], index: number): T[] {
  return list.filter((_, i) => i !== index);
}

export function moveItem<T>(list: readonly T[], from: number, to: number): T[] {
  if (from === to || to < 0 || to >= list.length) return [...list];
  const copy = [...list];
  const [item] = copy.splice(from, 1);
  if (item !== undefined) copy.splice(to, 0, item);
  return copy;
}

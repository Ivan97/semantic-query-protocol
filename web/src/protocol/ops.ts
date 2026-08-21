/**
 * 运算符元数据表。
 *
 * 这张表**不决定**哪些运算符可用 —— 那由 `FieldSpec.allowedOps` 决定。
 * 它只回答「这个运算符长什么样」：需要几个值、值是列表还是区间、怎么显示。
 */

import type { Agg, Granularity, Predicate, ValueType } from './types';
import { PredicateType } from './types';

/** 叶子谓词的取值形态。UI 据此决定渲染哪种输入控件。 */
export const OperandShape = {
  /** 单个字面量 —— eq / ne / gt / gte / lt / lte */
  SINGLE: 'single',
  /** 字面量列表 —— in / notIn */
  LIST: 'list',
  /** 上下界 —— between */
  RANGE: 'range',
  /** 无值 —— isNull / isNotNull */
  NONE: 'none',
  /** 文本模式 —— like / startsWith / endsWith */
  PATTERN: 'pattern',
  /** 扩展运算符，元数与值类型由 `model.operators` 声明 */
  EXTENSION: 'extension',
} as const;
export type OperandShape = (typeof OperandShape)[keyof typeof OperandShape];

export interface OpMeta {
  name: string;
  label: string;
  shape: OperandShape;
  /** like 必须显式给 escape，否则 `LIKE_ESCAPE_REQUIRED`。 */
  escapeRequired?: boolean;
  /** 是否支持 ignoreCase（触发 caseInsensitiveMatch 能力检查）。 */
  supportsIgnoreCase?: boolean;
}

const META: Record<string, OpMeta> = {
  [PredicateType.EQ]: { name: 'eq', label: '等于', shape: OperandShape.SINGLE },
  [PredicateType.NE]: { name: 'ne', label: '不等于', shape: OperandShape.SINGLE },
  [PredicateType.GT]: { name: 'gt', label: '大于', shape: OperandShape.SINGLE },
  [PredicateType.GTE]: { name: 'gte', label: '大于等于', shape: OperandShape.SINGLE },
  [PredicateType.LT]: { name: 'lt', label: '小于', shape: OperandShape.SINGLE },
  [PredicateType.LTE]: { name: 'lte', label: '小于等于', shape: OperandShape.SINGLE },
  [PredicateType.IN]: { name: 'in', label: '属于', shape: OperandShape.LIST },
  [PredicateType.NOT_IN]: { name: 'notIn', label: '不属于', shape: OperandShape.LIST },
  [PredicateType.BETWEEN]: { name: 'between', label: '区间', shape: OperandShape.RANGE },
  [PredicateType.IS_NULL]: { name: 'isNull', label: '为空', shape: OperandShape.NONE },
  [PredicateType.IS_NOT_NULL]: { name: 'isNotNull', label: '非空', shape: OperandShape.NONE },
  [PredicateType.LIKE]: {
    name: 'like',
    label: '模糊匹配',
    shape: OperandShape.PATTERN,
    escapeRequired: true,
    supportsIgnoreCase: true,
  },
  [PredicateType.STARTS_WITH]: {
    name: 'startsWith',
    label: '前缀',
    shape: OperandShape.PATTERN,
    supportsIgnoreCase: true,
  },
  [PredicateType.ENDS_WITH]: {
    name: 'endsWith',
    label: '后缀',
    shape: OperandShape.PATTERN,
    supportsIgnoreCase: true,
  },
};

export function opMeta(op: string): OpMeta {
  const known = META[op];
  if (known) return known;
  // `x:` 扩展运算符：名字由模型声明，形态统一按 args 列表处理。
  return { name: op, label: op, shape: OperandShape.EXTENSION };
}

export function isLogical(p: Predicate): p is Extract<Predicate, { type: 'and' | 'or' | 'not' }> {
  return p.type === PredicateType.AND || p.type === PredicateType.OR || p.type === PredicateType.NOT;
}

export function isExtensionOp(op: string): boolean {
  return op.startsWith('x:');
}

// ---------------------------------------------------------------- 展示用文案

export const AGG_LABEL: Record<Agg, string> = {
  sum: '求和',
  avg: '平均',
  min: '最小',
  max: '最大',
  count: '计数',
  countDistinct: '去重计数',
};

export const GRANULARITY_LABEL: Record<Granularity, string> = {
  hour: '小时',
  day: '日',
  week: '周',
  month: '月',
  quarter: '季',
  year: '年',
};

export const VALUE_TYPE_LABEL: Record<ValueType, string> = {
  string: 'string',
  int: 'int',
  decimal: 'decimal',
  bool: 'bool',
  date: 'date',
  timestamp: 'timestamp',
  null: 'null',
  relative: 'relative',
};

/**
 * 触发某项能力检查的查询特性 —— 用于「这个引擎表达不了」的提示文案。
 * 与 docs/dialect.md 的能力清单同源。
 */
export const CAPABILITY_TRIGGER: Record<string, string> = {
  nullsOrdering: 'orderBy[i].nulls',
  caseInsensitiveMatch: 'TextMatch.ignoreCase',
  filteredMeasure: 'MeasureProjection.where',
  comparePeriod: 'MeasureProjection.compare',
  scopeAll: 'MeasureProjection.scope = all',
  timeFill: 'DimensionProjection.fill',
  orPredicate: 'Predicate.Or',
  notPredicate: 'Predicate.Not',
  cursorPagination: 'page.cursor',
};

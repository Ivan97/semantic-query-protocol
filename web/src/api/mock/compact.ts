/**
 * 紧凑形式 → 规范形式的脱糖。语法参考 docs/compact-binding.md。
 *
 * 两条性质靠这个实现兑现：
 *   1. 单向、无损、确定性全函数 —— 同一输入必然产出同一结果，
 *      于是脱糖后的 queryHash 与手写规范形式的 queryHash 逐字节相同。
 *   2. 表达不了就报错，**绝不猜测**。
 *
 * 报错的 target 是**用户实际写的东西**（`mobile.op`），不是脱糖后的
 * JSON Pointer —— 报 `/where/type` 等于让人自己去猜对应关系。
 */

import type {
  Agg,
  DatePart,
  Granularity,
  Literal,
  ModelSpec,
  Predicate,
  Query,
} from '../../protocol/types';
import { FieldKind } from '../../protocol/types';
import { fieldOf } from './models';
import type { Violation } from '../types';
import { MOCK_CATEGORY } from './violations';

const RESERVED = new Set([
  'select',
  'orderBy',
  'limit',
  'cursor',
  'tenant',
  'actor',
  'purpose',
  'waitMs',
  'timeoutMs',
  'maxBytesScanned',
  'echo',
]);

const MODIFIERS = new Set(['op', 'ic', 'escape']);
const GRANULARITIES = new Set<string>(['hour', 'day', 'week', 'month', 'quarter', 'year']);
// 抽取与截断共用 : 槽位。两个集合不重叠，所以互斥是语法保证的。
const DATE_PARTS = new Set<string>([
  'hourOfDay',
  'dayOfWeek',
  'dayOfMonth',
  'dayOfYear',
  'monthOfYear',
  'quarterOfYear',
]);
const AGGS = new Set<string>(['sum', 'avg', 'min', 'max', 'count', 'countDistinct']);

export interface CompactResult {
  ok: boolean;
  violations: Violation[];
  query: Query | null;
}

interface Bag {
  violations: Violation[];
}

function fail(bag: Bag, code: string, message: string, target: string): void {
  bag.violations.push({ code, category: MOCK_CATEGORY, message, target, retryable: false });
}

/** 按未转义的分隔符切分。`\,` 表示字面逗号。 */
function splitUnescaped(text: string, sep: string): string[] {
  const parts: string[] = [];
  let buffer = '';
  for (let i = 0; i < text.length; i += 1) {
    if (text[i] === '\\' && i + 1 < text.length) {
      buffer += text[i + 1];
      i += 1;
      continue;
    }
    if (text.startsWith(sep, i)) {
      parts.push(buffer);
      buffer = '';
      i += sep.length - 1;
      continue;
    }
    buffer += text[i];
  }
  parts.push(buffer);
  return parts;
}

function hasUnescaped(text: string, sep: string): boolean {
  return splitUnescaped(text, sep).length > 1;
}

function literalFor(model: ModelSpec, field: string, raw: string, bag: Bag): Literal | null {
  const spec = fieldOf(model, field);
  if (!spec) return null;
  // 类型不从字面量猜，从 schema 来 —— 这是紧凑形式最重要的一条设计。
  switch (spec.type) {
    case 'int': {
      if (!/^-?\d+$/.test(raw)) {
        fail(
          bag,
          'COMPACT_SYNTAX_ERROR',
          `Field "${field}" is int, but "${raw}" is not an integer.`,
          field,
        );
        return null;
      }
      return { t: 'int', v: Number(raw) };
    }
    case 'bool':
      return { t: 'bool', v: raw === 'true' };
    default:
      return { t: spec.type, v: raw };
  }
}

export function desugar(model: ModelSpec, queryString: string): CompactResult {
  const bag: Bag = { violations: [] };
  const params = new URLSearchParams(queryString.replace(/^\?/, ''));

  // ---- select（必填）
  const selectRaw = params.get('select');
  if (!selectRaw) {
    fail(bag, 'COMPACT_SYNTAX_ERROR', 'select 是必填参数。', 'select');
    return { ok: false, violations: bag.violations, query: null };
  }

  const select = parseSelect(model, selectRaw, bag);

  // ---- 字段条件，按首次出现顺序合取
  const leaves: Predicate[] = [];
  const seen = new Set<string>();
  for (const [key] of params) {
    const [name = '', modifier] = key.split('.');
    if (RESERVED.has(name)) continue;
    if (modifier && !MODIFIERS.has(modifier)) {
      fail(bag, 'COMPACT_UNKNOWN_MODIFIER', `未知修饰符 "${modifier}"。`, key);
      continue;
    }
    if (seen.has(name)) continue;
    seen.add(name);

    const leaf = parseFilter(model, params, name, bag);
    if (leaf) leaves.push(leaf);
  }

  // ---- 组装
  const query: Query = { model: model.name, select };
  // 单个条件不包 and，两个及以上才包 —— 这条规则保证脱糖结果确定。
  if (leaves.length === 1) query.where = leaves[0];
  else if (leaves.length > 1) query.where = { type: 'and', operands: leaves };

  const orderByRaw = params.get('orderBy');
  if (orderByRaw) query.orderBy = parseOrderBy(orderByRaw, bag);

  const limit = params.get('limit');
  const cursor = params.get('cursor');
  if (limit !== null || cursor !== null) {
    query.page = {};
    if (limit !== null) query.page.limit = Number(limit);
    if (cursor !== null) query.page.cursor = cursor;
  }

  const tenant = params.get('tenant');
  const actor = params.get('actor');
  const purpose = params.get('purpose');
  if (tenant !== null || actor !== null || purpose !== null) {
    query.context = {};
    if (tenant !== null) query.context.tenant = tenant;
    if (actor !== null) query.context.actor = actor;
    if (purpose !== null) query.context.purpose = purpose;
  }

  const options: Record<string, number> = {};
  for (const key of ['waitMs', 'timeoutMs', 'maxBytesScanned'] as const) {
    const raw = params.get(key);
    if (raw !== null) options[key] = Number(raw);
  }
  if (Object.keys(options).length > 0) query.options = options;

  const ok = bag.violations.length === 0;
  return { ok, violations: bag.violations, query: ok ? query : null };
}

function parseSelect(model: ModelSpec, raw: string, bag: Bag): Query['select'] {
  const out: Query['select'] = [];
  for (const item of splitUnescaped(raw, ',')) {
    if (item === '') continue;
    const [head = '', qualifier] = item.includes('@') ? item.split('@') : item.split(':');
    const spec = fieldOf(model, head);
    if (!spec) {
      fail(bag, 'FIELD_NOT_FOUND', `模型里没有字段 "${head}"。`, 'select');
      continue;
    }

    if (item.includes('@')) {
      if (!qualifier || !AGGS.has(qualifier)) {
        fail(bag, 'COMPACT_SYNTAX_ERROR', `未知聚合 "${qualifier ?? ''}"。`, 'select');
        continue;
      }
      const agg = qualifier as Agg;
      // 别名规则是确定性的：gmv@avg → gmv_avg。紧凑形式不支持自定义别名。
      out.push({ kind: FieldKind.MEASURE, measure: head, agg, as: `${head}_${agg}` });
      continue;
    }

    if (qualifier !== undefined) {
      const isGranularity = GRANULARITIES.has(qualifier);
      const isDatePart = DATE_PARTS.has(qualifier);
      if (!isGranularity && !isDatePart) {
        fail(bag, 'COMPACT_SYNTAX_ERROR', `未知时间分桶 "${qualifier}"。`, 'select');
        continue;
      }
      out.push({
        kind: FieldKind.DIMENSION,
        field: head,
        ...(isGranularity
          ? { granularity: qualifier as Granularity }
          : { datePart: qualifier as DatePart }),
        as: head,
      });
      continue;
    }

    if (spec.kind === FieldKind.MEASURE) out.push({ kind: FieldKind.MEASURE, measure: head, as: head });
    else out.push({ kind: FieldKind.DIMENSION, field: head, as: head });
  }
  return out;
}

function parseFilter(
  model: ModelSpec,
  params: URLSearchParams,
  name: string,
  bag: Bag,
): Predicate | null {
  const explicitOp = params.get(`${name}.op`);
  const escape = params.get(`${name}.escape`);
  const ignoreCase = params.get(`${name}.ic`) === 'true';
  const raw = params.get(name);

  if (explicitOp === 'isNull' || explicitOp === 'isNotNull') {
    if (raw !== null) {
      fail(
        bag,
        'COMPACT_SYNTAX_ERROR',
        `${explicitOp} 不接受值。`,
        name,
      );
      return null;
    }
    return { type: explicitOp, field: name };
  }

  if (raw === null) {
    fail(bag, 'COMPACT_SYNTAX_ERROR', `条件 "${name}" 缺少值。`, name);
    return null;
  }

  if (explicitOp && explicitOp.startsWith('x:')) {
    fail(bag, 'COMPACT_UNSUPPORTED', '扩展运算符只能用规范形式表达。', `${name}.op`);
    return null;
  }

  // 运算符推导：`..` → between，多值 → in，单值 → eq。
  const isRange = hasUnescaped(raw, '..');
  const isList = hasUnescaped(raw, ',');
  const op = explicitOp ?? (isRange ? 'between' : isList ? 'in' : 'eq');

  if (op === 'between') {
    const [lowerRaw = '', upperRaw = ''] = splitUnescaped(raw, '..');
    if (lowerRaw === '' && upperRaw === '') {
      fail(bag, 'BETWEEN_BOTH_UNBOUNDED', '两侧都无界不是一个条件。', name);
      return null;
    }
    const lower = lowerRaw === '' ? null : literalFor(model, name, lowerRaw, bag);
    const upper = upperRaw === '' ? null : literalFor(model, name, upperRaw, bag);
    if (lowerRaw !== '' && !lower) return null;
    if (upperRaw !== '' && !upper) return null;
    // 区间默认半开 [lower, upper)。要闭区间就用规范形式显式声明。
    return {
      type: 'between',
      field: name,
      lower,
      upper,
      lowerInclusive: true,
      upperInclusive: false,
    };
  }

  if (op === 'in' || op === 'notIn') {
    const values: Literal[] = [];
    for (const part of splitUnescaped(raw, ',')) {
      const lit = literalFor(model, name, part, bag);
      if (!lit) return null;
      values.push(lit);
    }
    return { type: op, field: name, values };
  }

  if (op === 'like' || op === 'startsWith' || op === 'endsWith') {
    const leaf: Predicate = { type: op, field: name, pattern: raw };
    if (escape) leaf.escape = escape;
    if (ignoreCase) leaf.ignoreCase = true;
    return leaf;
  }

  if (['eq', 'ne', 'gt', 'gte', 'lt', 'lte'].includes(op)) {
    const lit = literalFor(model, name, raw, bag);
    if (!lit) return null;
    return { type: op as 'eq', field: name, value: lit };
  }

  fail(bag, 'COMPACT_SYNTAX_ERROR', `未知运算符 "${op}"。`, `${name}.op`);
  return null;
}

function parseOrderBy(raw: string, bag: Bag): Query['orderBy'] {
  const out: NonNullable<Query['orderBy']> = [];
  for (const item of splitUnescaped(raw, ',')) {
    if (item === '') continue;
    const [ref = '', direction, nulls] = item.split(':');
    const term: NonNullable<Query['orderBy']>[number] = { ref };
    if (direction) {
      if (direction !== 'asc' && direction !== 'desc') {
        fail(bag, 'COMPACT_SYNTAX_ERROR', `未知排序方向 "${direction}"。`, 'orderBy');
        continue;
      }
      term.direction = direction;
    }
    if (nulls) {
      if (nulls !== 'first' && nulls !== 'last') {
        fail(bag, 'COMPACT_SYNTAX_ERROR', `未知 nulls 位置 "${nulls}"。`, 'orderBy');
        continue;
      }
      term.nulls = nulls;
    }
    out.push(term);
  }
  return out;
}

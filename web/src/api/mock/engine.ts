/**
 * mock 的迷你查询引擎：在 10 行种子数据上真的做一遍
 * 过滤 → 分组 → 聚合 → 排序 → 截断。
 *
 * 之所以不返回写死的结果集：写死的话，筛选器改了什么都看不出来，
 * 而「筛选到底生效没有」正是这套协议要解决的问题本身。
 */

import type {
  Agg,
  DatePart,
  FieldSpec,
  Granularity,
  Literal,
  ModelSpec,
  Predicate,
  Projection,
  Query,
} from '../../protocol/types';
import { FieldKind, PredicateType } from '../../protocol/types';
import { aliasOf } from '../../protocol/mutate';
import { cell, fromCents, SEED_ROWS, toCents, type CellValue, type SeedRow } from './seed';
import { fieldOf } from './models';

export interface Group {
  keys: CellValue[];
  rows: SeedRow[];
}

export interface EvaluatedRow {
  cells: CellValue[];
}

export interface Evaluated {
  rows: EvaluatedRow[];
  truncated: boolean;
  /**
   * 被谁截的。`requestLimit` 是请求自己设的 limit（可以接着翻页），
   * `policyLimit` 是模型上限把结果削掉了 —— 后者**不给游标**：
   * 那不是分页走到了下一页，给个游标会诱导调用方以为还能翻出剩下的。
   */
  truncatedBy: 'requestLimit' | 'policyLimit' | null;
  nextCursor: string | null;
}

/**
 * 游标是引擎自定义的黑盒，协议只承诺原样传回。
 * 这里编码成 base64 的 `o=<offset>`，与 ConsoleServer 的形态一致 ——
 * 换个引擎换个编码，协议一个字都不用改。
 */
const CURSOR_PREFIX = 'o=';

function encodeCursor(offset: number): string {
  // base64url 且不带 padding —— 与方言签发的形态一致。
  return btoa(`${CURSOR_PREFIX}${offset}`).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function decodeCursor(cursor: string | undefined): number {
  if (!cursor) return 0;
  try {
    const text = atob(cursor.replace(/-/g, '+').replace(/_/g, '/'));
    if (!text.startsWith(CURSOR_PREFIX)) return 0;
    const offset = Number.parseInt(text.slice(CURSOR_PREFIX.length), 10);
    return Number.isFinite(offset) && offset > 0 ? offset : 0;
  } catch {
    return 0;
  }
}

// ---------------------------------------------------------------- 谓词求值

function literalText(lit: Literal): string {
  return lit.v === undefined ? '' : String(lit.v);
}

function compare(fieldType: string, left: CellValue, right: Literal): number {
  if (left === null) return NaN;
  if (fieldType === 'decimal') {
    const a = toCents(String(left));
    const b = toCents(literalText(right));
    return a === b ? 0 : a < b ? -1 : 1;
  }
  if (fieldType === 'int') {
    const a = Number(left);
    const b = Number(right.v ?? 0);
    return a === b ? 0 : a < b ? -1 : 1;
  }
  const a = String(left);
  const b = literalText(right);
  return a === b ? 0 : a < b ? -1 : 1;
}

function likeToRegExp(pattern: string, ignoreCase: boolean): RegExp {
  const escaped = pattern.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const body = escaped.replace(/%/g, '.*').replace(/_/g, '.');
  return new RegExp(`^${body}$`, ignoreCase ? 'i' : '');
}

/** 对一行求值。`resolve` 决定字段值从哪来（明细行 or 聚合后的组）。 */
export function evalPredicate(
  node: Predicate,
  model: ModelSpec,
  resolve: (field: string) => CellValue,
  onlyKind?: FieldKind,
): boolean {
  switch (node.type) {
    case PredicateType.AND:
      // 空 operands = 恒真，写进规范的语义。
      return node.operands.every((child) => evalPredicate(child, model, resolve, onlyKind));
    case PredicateType.OR:
      // 空 operands = 恒假。
      return node.operands.length > 0
        ? node.operands.some((child) => evalPredicate(child, model, resolve, onlyKind))
        : false;
    case PredicateType.NOT:
      return !evalPredicate(node.operand, model, resolve, onlyKind);
    default:
      break;
  }

  const leaf = node as Extract<Predicate, { field: string }>;
  const spec = fieldOf(model, leaf.field);
  if (!spec) return true;
  // 分趟求值：WHERE 只看维度叶子，HAVING 只看度量叶子。
  if (onlyKind && spec.kind !== onlyKind) return true;

  const value = resolve(leaf.field);

  switch (node.type) {
    case PredicateType.EQ:
      return compare(spec.type, value, node.value) === 0;
    case PredicateType.NE:
      return value !== null && compare(spec.type, value, node.value) !== 0;
    case PredicateType.GT:
      return compare(spec.type, value, node.value) > 0;
    case PredicateType.GTE:
      return compare(spec.type, value, node.value) >= 0;
    case PredicateType.LT:
      return compare(spec.type, value, node.value) < 0;
    case PredicateType.LTE:
      return compare(spec.type, value, node.value) <= 0;
    case PredicateType.IN:
      return node.values.some((lit) => compare(spec.type, value, lit) === 0);
    case PredicateType.NOT_IN:
      return value !== null && !node.values.some((lit) => compare(spec.type, value, lit) === 0);
    case PredicateType.BETWEEN: {
      const lowerOk =
        node.lower === null
          ? true
          : node.lowerInclusive === false
            ? compare(spec.type, value, node.lower) > 0
            : compare(spec.type, value, node.lower) >= 0;
      const upperOk =
        node.upper === null
          ? true
          : node.upperInclusive === true
            ? compare(spec.type, value, node.upper) <= 0
            : compare(spec.type, value, node.upper) < 0;
      return lowerOk && upperOk;
    }
    case PredicateType.IS_NULL:
      return value === null;
    case PredicateType.IS_NOT_NULL:
      return value !== null;
    case PredicateType.LIKE:
      return value !== null && likeToRegExp(node.pattern, node.ignoreCase === true).test(String(value));
    case PredicateType.STARTS_WITH:
      return value !== null && String(value).startsWith(node.pattern);
    case PredicateType.ENDS_WITH:
      return value !== null && String(value).endsWith(node.pattern);
    default:
      // `x:` 扩展运算符：mock 不实现几何判定，一律放行。
      return true;
  }
}

// ---------------------------------------------------------------- 分组与聚合

/**
 * 时间分量抽取。返回的是数字的字符串形态，不是截断后的时间值。
 *
 * dayOfWeek 用 ISO 编号（1 = 周一 … 7 = 周日）。JS 的 getUTCDay() 是周日 = 0，
 * 所以要绕一下 —— 与协议钉死的那个基准对齐，不是跟着宿主语言走。
 */
function extractPart(value: string, part: DatePart): string {
  const [datePortion = '', timePortion = ''] = value.split(' ');
  const [y = '1970', m = '01', d = '01'] = datePortion.split('-');
  const [hh = '00'] = timePortion.split(':');
  const date = new Date(`${y}-${m}-${d}T00:00:00Z`);
  switch (part) {
    case 'hourOfDay':
      return String(Number(hh));
    case 'dayOfWeek':
      return String(((date.getUTCDay() + 6) % 7) + 1);
    case 'dayOfMonth':
      return String(Number(d));
    case 'dayOfYear': {
      const jan1 = Date.UTC(Number(y), 0, 1);
      return String(Math.floor((date.getTime() - jan1) / 86_400_000) + 1);
    }
    case 'monthOfYear':
      return String(Number(m));
    case 'quarterOfYear':
      return String(Math.floor((Number(m) - 1) / 3) + 1);
    default:
      return value;
  }
}

function truncate(value: string, granularity: Granularity | undefined): string {
  if (!granularity || granularity === 'day' || granularity === 'hour') return value;
  const [y = '1970', m = '01', d = '01'] = value.split('-');
  switch (granularity) {
    case 'month':
      return `${y}-${m}-01`;
    case 'year':
      return `${y}-01-01`;
    case 'quarter': {
      const q = Math.floor((Number(m) - 1) / 3) * 3 + 1;
      return `${y}-${String(q).padStart(2, '0')}-01`;
    }
    case 'week': {
      const date = new Date(`${y}-${m}-${d}T00:00:00Z`);
      const dow = (date.getUTCDay() + 6) % 7; // weekStart = monday
      date.setUTCDate(date.getUTCDate() - dow);
      return date.toISOString().slice(0, 10);
    }
    default:
      return value;
  }
}

function aggregate(rows: SeedRow[], spec: FieldSpec, agg: Agg): CellValue {
  const raw = rows.map((row) => cell(row, spec.name)).filter((v) => v !== null);
  if (agg === 'count') return rows.length;
  if (agg === 'countDistinct') return new Set(raw.map(String)).size;
  if (raw.length === 0) return null;

  if (spec.type === 'decimal') {
    const cents = raw.map((v) => toCents(String(v)));
    switch (agg) {
      case 'sum':
        return fromCents(cents.reduce((a, b) => a + b, 0n));
      case 'avg':
        return fromCents(cents.reduce((a, b) => a + b, 0n) / BigInt(cents.length));
      case 'max':
        return fromCents(cents.reduce((a, b) => (b > a ? b : a)));
      case 'min':
        return fromCents(cents.reduce((a, b) => (b < a ? b : a)));
      default:
        return null;
    }
  }

  const nums = raw.map(Number);
  switch (agg) {
    case 'sum':
      return nums.reduce((a, b) => a + b, 0);
    case 'avg':
      return nums.reduce((a, b) => a + b, 0) / nums.length;
    case 'max':
      return Math.max(...nums);
    case 'min':
      return Math.min(...nums);
    default:
      return null;
  }
}

function aggOf(projection: Extract<Projection, { kind: 'measure' }>, spec: FieldSpec): Agg {
  return projection.agg ?? spec.defaultAgg ?? 'sum';
}

// ---------------------------------------------------------------- 主流程

export function evaluate(query: Query, model: ModelSpec): Evaluated {
  // ① WHERE：只看维度叶子，作用在明细行上。
  const filtered = query.where
    ? SEED_ROWS.filter((row) =>
        evalPredicate(query.where as Predicate, model, (f) => cell(row, f), FieldKind.DIMENSION),
      )
    : [...SEED_ROWS];

  const dimensions = query.select.filter((p) => p.kind === FieldKind.DIMENSION);
  const measures = query.select.filter((p) => p.kind === FieldKind.MEASURE);

  // ② 分组。没有维度投影就是单组全量聚合；没有度量投影就是明细去重。
  const buckets = new Map<string, Group>();
  for (const row of filtered) {
    const keys = dimensions.map((d) => {
      const raw = cell(row, d.field);
      const spec = fieldOf(model, d.field);
      if (!spec?.temporal || raw === null) return raw;
      // 互斥由校验保证，这里不会两个都进
      if (d.datePart) return extractPart(String(raw), d.datePart);
      return truncate(String(raw), d.granularity);
    });
    const key = JSON.stringify(keys);
    const bucket = buckets.get(key);
    if (bucket) bucket.rows.push(row);
    else buckets.set(key, { keys, rows: [row] });
  }

  // ③ 聚合。
  let groups = [...buckets.values()].map((group) => {
    const values = new Map<string, CellValue>();
    for (const m of measures) {
      const spec = fieldOf(model, m.measure);
      if (!spec) continue;
      // filtered measure：SUM(CASE WHEN ... END)
      const rows = m.where
        ? group.rows.filter((row) =>
            evalPredicate(m.where as Predicate, model, (f) => cell(row, f), FieldKind.DIMENSION),
          )
        : group.rows;
      values.set(aliasOf(m), aggregate(rows, spec, aggOf(m, spec)));
      if (!values.has(spec.name)) values.set(spec.name, aggregate(rows, spec, aggOf(m, spec)));
    }
    return { group, values };
  });

  // ④ HAVING：度量叶子作用在聚合后的组上。
  if (query.where) {
    groups = groups.filter((g) =>
      evalPredicate(
        query.where as Predicate,
        model,
        (f) => g.values.get(f) ?? null,
        FieldKind.MEASURE,
      ),
    );
  }

  // ⑤ 组装成与 select 顺序一致的行。
  const rows: EvaluatedRow[] = groups.map(({ group, values }) => ({
    cells: query.select.map((p) =>
      p.kind === FieldKind.DIMENSION
        ? group.keys[dimensions.indexOf(p)] ?? null
        : values.get(aliasOf(p)) ?? null,
    ),
  }));

  // ⑥ 排序 + 游标 + 截断。
  const sorted = applyOrder(rows, query);
  const offset = decodeCursor(query.page?.cursor);
  const page = sorted.slice(offset);
  const limit = query.page?.limit;

  // 没写 limit 时用模型声明的 maxSize 兜底 —— 不是凭空拍一个数字，
  // 是模型自己声明的上限。声明了却发无界查询，才是让那条声明失去意义。
  if (typeof limit !== 'number' || limit < 0) {
    const cap = model.limits?.maxSize ?? 0;
    if (cap > 0 && page.length >= cap) {
      return {
        rows: page.slice(0, cap),
        truncated: true,
        truncatedBy: 'policyLimit',
        nextCursor: null,
      };
    }
    return { rows: page, truncated: false, truncatedBy: null, nextCursor: null };
  }

  const truncated = page.length > limit;
  return {
    rows: page.slice(0, limit),
    truncated,
    truncatedBy: truncated ? 'requestLimit' : null,
    nextCursor: truncated ? encodeCursor(offset + limit) : null,
  };
}

function applyOrder(rows: EvaluatedRow[], query: Query): EvaluatedRow[] {
  const terms = query.orderBy ?? [];
  if (terms.length === 0) return rows;
  const aliases = query.select.map(aliasOf);

  return [...rows].sort((left, right) => {
    for (const term of terms) {
      const index = aliases.indexOf(term.ref);
      if (index < 0) continue;
      const a = left.cells[index];
      const b = right.cells[index];
      if (a === null || b === null) {
        if (a === b) continue;
        const nullsLast = term.nulls !== 'first';
        return a === null ? (nullsLast ? 1 : -1) : nullsLast ? -1 : 1;
      }
      const numeric = !Number.isNaN(Number(a)) && !Number.isNaN(Number(b));
      const diff = numeric ? Number(a) - Number(b) : String(a).localeCompare(String(b));
      if (diff !== 0) return term.direction === 'desc' ? -diff : diff;
    }
    return 0;
  });
}

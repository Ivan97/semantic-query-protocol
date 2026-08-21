/**
 * mock 的 SqlBuilder —— 两个方言，一份查询。
 *
 * 一条不可让步的规则：**没有值能进入 SQL 文本**。每个字面量都变成 `?`，
 * 值进 `parameters`。前端展示时也不许拼回去 —— 拼回去就等于把注入面
 * 又画到了界面上。
 */

import { aliasOf } from '../../protocol/mutate';
import type {
  DatePart,
  DimensionProjection,
  Granularity,
  Literal,
  MeasureProjection,
  ModelSpec,
  Predicate,
  Projection,
  Query,
  ValueType,
} from '../../protocol/types';
import { DialectName, FieldKind, PredicateType } from '../../protocol/types';
import { fieldOf, physicalOf } from './models';
import { ApiError } from '../types';
import type { SqlParameter, SqlPlan } from '../types';

interface Ctx {
  model: ModelSpec;
  dialect: DialectName;
  params: SqlParameter[];
  /** 度量字段 → 它在 select 里的那些投影。HAVING 引用度量时要复用同一个表达式。 */
  projected: Map<string, MeasureProjection[]>;
}

const JAVA_TYPE: Record<ValueType, string> = {
  string: 'String',
  int: 'Long',
  decimal: 'BigDecimal',
  bool: 'Boolean',
  date: 'Date',
  timestamp: 'Timestamp',
  null: 'Object',
  relative: 'String',
};

function quote(name: string): string {
  return `\`${name}\``;
}

/** 语义字段名 → 物理列名。物理细节关在这一层，调用方看不到。 */
function column(ctx: Ctx, field: string): string {
  const key = physicalOf(ctx.model)?.partitionKeys.find((k) => k.field === field);
  return quote(key ? key.column : field);
}

/** 分区字段的日期要按物理格式落库：2026-08-01 → 20260801。 */
function physicalValue(ctx: Ctx, field: string, lit: Literal): string {
  const key = physicalOf(ctx.model)?.partitionKeys.find((k) => k.field === field);
  const text = lit.v === undefined ? '' : String(lit.v);
  if (key && key.format === 'yyyyMMdd') return text.replace(/-/g, '');
  return text;
}

/**
 * 谓词里引用一个字段时该写什么。
 *
 * `aggregate`（即 HAVING 子句）为 true 时，度量要展开成**它在 select 里的
 * 那个表达式** —— 不是别名，也不是照着字段名另拼一个 `SUM(col)`。
 *
 * 后者曾经是个真 bug：带条件的度量在 select 里是
 * `SUM(CASE WHEN channel='app' THEN gmv END)`、在 HAVING 里却成了 `SUM(gmv)`，
 * 于是过滤打在一个用户根本看不见的数上 —— 结果里那一列明明小于阈值却被放行。
 */
function refExpr(ctx: Ctx, field: string, aggregate: boolean): string {
  if (!aggregate) return column(ctx, field);
  const spec = fieldOf(ctx.model, field);
  if (spec?.kind !== FieldKind.MEASURE) return column(ctx, field);

  const projections = ctx.projected.get(field) ?? [];

  // ① 有同名输出列就用它 —— HAVING 里写字段名，指的显然是那一列。
  const sameName = projections.find((m) => aliasOf(m) === field);
  if (sameName) return measureExpr(ctx, sameName);

  const shapes = new Map<string, MeasureProjection>();
  for (const m of projections) {
    const key = `${m.agg ?? spec.defaultAgg ?? 'sum'}|${JSON.stringify(m.where ?? null)}`;
    if (!shapes.has(key)) shapes.set(key, m);
  }

  // ② 只有一种聚合形态就用那一种。
  const only = [...shapes.values()][0];
  if (shapes.size === 1 && only) return measureExpr(ctx, only);

  // ③ 多种形态又没有同名列 —— 「均值 ≥ 1500」和「总和 ≥ 1500」是两个不同的
  //    问题，挑一个是在替调用方做决定。响亮地拒绝。
  if (shapes.size > 1) {
    throw new ApiError(
      400,
      'QUERY_NOT_TRANSLATABLE',
      `HAVING 里引用了度量 "${field}"，但它在 select 里以 ${shapes.size} 种聚合形态出现，` +
        `又没有同名输出列 —— 无法判定指的是哪一个。给其中一列起名叫 "${field}"，` +
        `或者把条件写到那一列的别名上。`,
    );
  }
  // 压根没投影过：按模型声明的默认聚合展开。
  const agg = spec.defaultAgg ?? 'sum';
  return `${agg.toUpperCase()}(${column(ctx, field)})`;
}

/** 一个度量投影的完整聚合表达式。select 与 HAVING **共用这一份**。 */
function measureExpr(ctx: Ctx, projection: MeasureProjection): string {
  const spec = fieldOf(ctx.model, projection.measure);
  const agg = (projection.agg ?? spec?.defaultAgg ?? 'sum').toUpperCase();
  const col = column(ctx, projection.measure);
  if (!projection.where) return `${agg}(${col})`;
  // filtered measure —— 内层条件作用在原始行上，绝不能再聚合一层。
  return `${agg}(CASE WHEN ${predicateSql(ctx, projection.where, false)} THEN ${col} END)`;
}

function bind(ctx: Ctx, field: string, lit: Literal): string {
  ctx.params.push({
    index: ctx.params.length + 1,
    value: physicalValue(ctx, field, lit),
    javaType: JAVA_TYPE[lit.t],
  });
  return '?';
}

function bindRaw(ctx: Ctx, value: string, javaType: string): string {
  ctx.params.push({ index: ctx.params.length + 1, value, javaType });
  return '?';
}

// ---------------------------------------------------------------- 时间粒度

const MC_UNIT: Record<Granularity, string> = {
  hour: 'hh',
  day: 'dd',
  week: 'dd',
  month: 'mm',
  quarter: 'mm',
  year: 'yyyy',
};

/**
 * 时间分量抽取。
 *
 * dayOfWeek 的编号是协议钉死的 ISO（1 = 周一 … 7 = 周日）：MySQL 的
 * DAYOFWEEK() 是周日 = 1、WEEKDAY() 是周一 = 0，都不是协议要的那个，
 * 所以走 WEEKDAY + 1。名字里带 DAYOFWEEK 的那个恰恰是错的。
 */
function datePartExpr(ctx: Ctx, field: string, part: DatePart): string {
  const col = column(ctx, field);
  const mc = ctx.dialect === DialectName.MAXCOMPUTE;
  switch (part) {
    case 'hourOfDay':
      return `HOUR(${col})`;
    case 'dayOfWeek':
      return `(WEEKDAY(${col}) + 1)`;
    case 'dayOfMonth':
      return `DAYOFMONTH(${col})`;
    case 'dayOfYear':
      return mc ? `(DATEDIFF(${col}, DATETRUNC(${col}, 'yyyy'), 'dd') + 1)` : `DAYOFYEAR(${col})`;
    case 'monthOfYear':
      return `MONTH(${col})`;
    case 'quarterOfYear':
      return mc ? `FLOOR((MONTH(${col}) + 2) / 3)` : `QUARTER(${col})`;
    default:
      return col;
  }
}

function bucketExpr(ctx: Ctx, projection: DimensionProjection): string {
  if (projection.datePart) return datePartExpr(ctx, projection.field, projection.datePart);
  return truncExpr(ctx, projection.field, projection.granularity);
}

function truncExpr(ctx: Ctx, field: string, granularity: Granularity | undefined): string {
  const col = column(ctx, field);
  if (!granularity) return col;
  if (ctx.dialect === DialectName.MAXCOMPUTE) {
    return `DATETRUNC(${col}, '${MC_UNIT[granularity]}')`;
  }
  switch (granularity) {
    case 'day':
      return `DATE(${col})`;
    case 'month':
      return `DATE_FORMAT(${col}, '%Y-%m-01')`;
    case 'year':
      return `DATE_FORMAT(${col}, '%Y-01-01')`;
    case 'hour':
      return `DATE_FORMAT(${col}, '%Y-%m-%d %H:00:00')`;
    case 'week':
      return `DATE_SUB(${col}, INTERVAL WEEKDAY(${col}) DAY)`;
    case 'quarter':
      return `MAKEDATE(YEAR(${col}), 1) + INTERVAL QUARTER(${col}) - 1 QUARTER`;
    default:
      return col;
  }
}

// ---------------------------------------------------------------- 投影

function projectionSql(ctx: Ctx, projection: Projection): string {
  const alias = quote(aliasOf(projection));
  if (projection.kind === FieldKind.DIMENSION) {
    return `${bucketExpr(ctx, projection)} AS ${alias}`;
  }
  return `${measureExpr(ctx, projection)} AS ${alias}`;
}

// ---------------------------------------------------------------- 谓词

function predicateSql(ctx: Ctx, node: Predicate, aggregate: boolean): string {
  switch (node.type) {
    case PredicateType.AND:
      // 空 AND 是恒真。协议里没有恒真运算符，但空集合的语义是写进规范的。
      return node.operands.length === 0
        ? '1 = 1'
        : node.operands.map((c) => wrap(ctx, c, aggregate)).join(' AND ');
    case PredicateType.OR:
      return node.operands.length === 0
        ? '1 = 0'
        : node.operands.map((c) => wrap(ctx, c, aggregate)).join(' OR ');
    case PredicateType.NOT:
      return `NOT ${wrap(ctx, node.operand, aggregate)}`;
    default:
      break;
  }

  const leaf = node as Extract<Predicate, { field: string }>;
  const col = refExpr(ctx, leaf.field, aggregate);

  switch (node.type) {
    case PredicateType.EQ:
      return `${col} = ${bind(ctx, leaf.field, node.value)}`;
    case PredicateType.NE:
      return `${col} <> ${bind(ctx, leaf.field, node.value)}`;
    case PredicateType.GT:
      return `${col} > ${bind(ctx, leaf.field, node.value)}`;
    case PredicateType.GTE:
      return `${col} >= ${bind(ctx, leaf.field, node.value)}`;
    case PredicateType.LT:
      return `${col} < ${bind(ctx, leaf.field, node.value)}`;
    case PredicateType.LTE:
      return `${col} <= ${bind(ctx, leaf.field, node.value)}`;
    case PredicateType.IN:
      return `${col} IN (${node.values.map((v) => bind(ctx, leaf.field, v)).join(', ')})`;
    case PredicateType.NOT_IN:
      return `${col} NOT IN (${node.values.map((v) => bind(ctx, leaf.field, v)).join(', ')})`;
    case PredicateType.BETWEEN: {
      const parts: string[] = [];
      if (node.lower !== null) {
        parts.push(`${col} ${node.lowerInclusive === false ? '>' : '>='} ${bind(ctx, leaf.field, node.lower)}`);
      }
      if (node.upper !== null) {
        parts.push(`${col} ${node.upperInclusive === true ? '<=' : '<'} ${bind(ctx, leaf.field, node.upper)}`);
      }
      return parts.length > 0 ? `(${parts.join(' AND ')})` : '1 = 1';
    }
    case PredicateType.IS_NULL:
      return `${col} IS NULL`;
    case PredicateType.IS_NOT_NULL:
      return `${col} IS NOT NULL`;
    case PredicateType.LIKE:
      return `${col} LIKE ${bindRaw(ctx, node.pattern, 'String')}${node.escape ? ` ESCAPE '${node.escape}'` : ''}`;
    case PredicateType.STARTS_WITH:
      return `${col} LIKE ${bindRaw(ctx, `${node.pattern}%`, 'String')}`;
    case PredicateType.ENDS_WITH:
      return `${col} LIKE ${bindRaw(ctx, `%${node.pattern}`, 'String')}`;
    default: {
      const args = (node as { args?: Literal[] }).args ?? [];
      const bound = args.map((a) => bind(ctx, leaf.field, a)).join(', ');
      return `${node.type.replace(/:/g, '_')}(${col}${bound ? `, ${bound}` : ''})`;
    }
  }
}

function wrap(ctx: Ctx, node: Predicate, aggregate: boolean): string {
  const sql = predicateSql(ctx, node, aggregate);
  const composite =
    node.type === PredicateType.AND ||
    node.type === PredicateType.OR ||
    node.type === PredicateType.NOT;
  return composite ? `(${sql})` : sql;
}

/**
 * WHERE / HAVING 拆分。**由字段是不是聚合结果推导** —— 与 AST 的 clause 同源。
 * 只拆顶层 AND：更深的混合只能整体落在一侧，那也是引擎的真实行为。
 */
function splitClauses(query: Query, model: ModelSpec): { where: Predicate[]; having: Predicate[] } {
  const root = query.where;
  if (!root) return { where: [], having: [] };
  const where: Predicate[] = [];
  const having: Predicate[] = [];
  for (const term of flattenAnd(root)) {
    (isAggregate(term, model) ? having : where).push(term);
  }
  return { where, having };
}

/**
 * AND 是结合的，所以拍平之后再拆。
 * 不拍平的话，行级安全注入产生的 `AND(rowFilter, AND(dim, measure))` 会让
 * 里层那个混合 AND 整块落进 WHERE —— 聚合条件跑到 WHERE 里就是错的 SQL。
 */
function flattenAnd(node: Predicate): Predicate[] {
  if (node.type !== PredicateType.AND) return [node];
  return node.operands.flatMap(flattenAnd);
}

function isAggregate(node: Predicate, model: ModelSpec): boolean {
  if (node.type === PredicateType.AND || node.type === PredicateType.OR) {
    return node.operands.length > 0 && node.operands.every((c) => isAggregate(c, model));
  }
  if (node.type === PredicateType.NOT) return isAggregate(node.operand, model);
  const leaf = node as { field?: string };
  return leaf.field !== undefined && fieldOf(model, leaf.field)?.kind === FieldKind.MEASURE;
}

// ---------------------------------------------------------------- 顶层

export function buildSql(query: Query, model: ModelSpec, dialect: DialectName): SqlPlan {
  const projected = new Map<string, MeasureProjection[]>();
  for (const projection of query.select) {
    if (projection.kind !== FieldKind.MEASURE) continue;
    const list = projected.get(projection.measure) ?? [];
    list.push(projection);
    projected.set(projection.measure, list);
  }
  const ctx: Ctx = { model, dialect, params: [], projected };

  const selectList = query.select.map((p) => projectionSql(ctx, p)).join(', ');
  // 与后端同一条规则：带库名的（含点）原样用，否则加引号。
  const rawTable = physicalOf(model)?.table ?? model.name;
  const table = rawTable.includes('.') ? rawTable : quote(rawTable);

  // MySQL 的 hint 是 SELECT 后的行内注释，MaxCompute 的是前置的 set 语句。
  // 同一个中立名 `maxExecutionMs` / `splitSize`，两种落法，都在方言里。
  const inlineHint = dialect === DialectName.MYSQL ? mysqlHint(query) : '';
  const lines: string[] = [
    `SELECT ${inlineHint ? `${inlineHint} ` : ''}${selectList}`,
    `  FROM ${table}`,
  ];

  const { where, having } = splitClauses(query, model);
  if (where.length > 0) {
    // WHERE 作用在原始行上 —— 这里的度量字段不该被聚合
    lines.push(` WHERE ${where.map((t) => wrap(ctx, t, false)).join(' AND ')}`);
  }

  const groupBy = query.select
    .filter((p) => p.kind === FieldKind.DIMENSION)
    .map((p) => bucketExpr(ctx, p));
  const hasMeasure = query.select.some((p) => p.kind === FieldKind.MEASURE);
  if (groupBy.length > 0 && hasMeasure) lines.push(` GROUP BY ${groupBy.join(', ')}`);

  if (having.length > 0) {
    // HAVING 作用在聚合结果上 —— 度量展开成它在 select 里的那个表达式
    lines.push(`HAVING ${having.map((t) => wrap(ctx, t, true)).join(' AND ')}`);
  }

  const orderTerms = (query.orderBy ?? []).flatMap((term) => {
    const ref = quote(term.ref);
    const direction = (term.direction ?? 'asc').toUpperCase();
    const out: string[] = [];
    if (term.nulls) {
      // nullsOrdering 是 emulated —— 两个方言各有一种模拟写法，语义等价。
      const flag =
        dialect === DialectName.MAXCOMPUTE ? `IF(${ref} IS NULL, 1, 0)` : `ISNULL(${ref})`;
      out.push(`${flag} ${term.nulls === 'first' ? 'DESC' : 'ASC'}`);
    }
    out.push(`${ref} ${direction}`);
    return out;
  });
  if (orderTerms.length > 0) lines.push(` ORDER BY ${orderTerms.join(', ')}`);

  if (typeof query.page?.limit === 'number') {
    lines.push(` LIMIT ${bindRaw(ctx, String(query.page.limit), 'Long')}`);
  }

  const preamble = dialect === DialectName.MAXCOMPUTE ? maxComputePreamble(query) : '';
  const sql = lines.join('\n');
  return {
    preamble,
    sql,
    parameters: ctx.params,
    display: preamble ? `${preamble}\n${sql}` : sql,
  };
}

function mysqlHint(query: Query): string {
  const ms = query.options?.hints?.maxExecutionMs;
  return typeof ms === 'number' ? `/*+ MAX_EXECUTION_TIME(${ms}) */` : '';
}

/** hint 的中立语义名 → 引擎原生名。映射写在方言里，请求里永远是中立名。 */
function maxComputePreamble(query: Query): string {
  const hints = query.options?.hints ?? {};
  const native: Record<string, string> = {
    splitSize: 'odps.sql.mapper.split.size',
    priority: 'odps.instance.priority',
    engineMode: 'odps.sql.session.mode',
    dryRun: 'odps.sql.dryrun',
  };
  return Object.entries(hints)
    .filter(([name]) => name in native)
    .map(([name, value]) => `set ${native[name]}=${String(value)};`)
    .join('\n');
}

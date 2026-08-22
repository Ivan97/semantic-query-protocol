/**
 * 规范形式（Canonical JSON）的 TypeScript 映射。
 *
 * 形状的权威来源是 `schema/query.schema.json` 与 `schema/model.schema.json`
 * ——不是本文件，也不是 web/API.md 的散文描述。改这里之前先改 schema。
 */

// ---------------------------------------------------------------- 枚举闭集
// 一律走 const object + 派生联合类型：字符串字面量散落在代码里，
// 拼错就是「筛选没生效但界面看着正常」的经典形态。

export const ValueType = {
  STRING: 'string',
  INT: 'int',
  DECIMAL: 'decimal',
  BOOL: 'bool',
  DATE: 'date',
  TIMESTAMP: 'timestamp',
  NULL: 'null',
  RELATIVE: 'relative',
} as const;
export type ValueType = (typeof ValueType)[keyof typeof ValueType];

export const FieldKind = {
  DIMENSION: 'dimension',
  MEASURE: 'measure',
} as const;
export type FieldKind = (typeof FieldKind)[keyof typeof FieldKind];

export const Granularity = {
  HOUR: 'hour',
  DAY: 'day',
  WEEK: 'week',
  MONTH: 'month',
  QUARTER: 'quarter',
  YEAR: 'year',
} as const;
export type Granularity = (typeof Granularity)[keyof typeof Granularity];

/**
 * 时间分量抽取 —— 与 Granularity 互斥的另一种分桶。
 *
 * 截断保留周期（month -> 2026-01-01，date），抽取丢掉周期（monthOfYear -> 1，int），
 * 因此两年的一月并进同一个桶。结果列的类型是 int，不是那个字段声明的 date/timestamp。
 *
 * DAY_OF_WEEK 的编号是协议钉死的 ISO：1 = 周一 … 7 = 周日，不随引擎。
 * 没有 weekOfYear —— ISO 周恒以周一为界，与模型级 weekStart 冲突。
 */
export const DatePart = {
  HOUR_OF_DAY: 'hourOfDay',
  DAY_OF_WEEK: 'dayOfWeek',
  DAY_OF_MONTH: 'dayOfMonth',
  DAY_OF_YEAR: 'dayOfYear',
  MONTH_OF_YEAR: 'monthOfYear',
  QUARTER_OF_YEAR: 'quarterOfYear',
} as const;
export type DatePart = (typeof DatePart)[keyof typeof DatePart];

export const Agg = {
  SUM: 'sum',
  AVG: 'avg',
  MIN: 'min',
  MAX: 'max',
  COUNT: 'count',
  COUNT_DISTINCT: 'countDistinct',
} as const;
export type Agg = (typeof Agg)[keyof typeof Agg];

export const Scope = { PAGE: 'page', ALL: 'all' } as const;
export type Scope = (typeof Scope)[keyof typeof Scope];

export const Direction = { ASC: 'asc', DESC: 'desc' } as const;
export type Direction = (typeof Direction)[keyof typeof Direction];

export const NullsOrder = { FIRST: 'first', LAST: 'last' } as const;
export type NullsOrder = (typeof NullsOrder)[keyof typeof NullsOrder];


/** 能力三态。没有第四种「静默降级」—— 见 docs/dialect.md#capabilities。 */
export const Support = {
  NATIVE: 'native',
  EMULATED: 'emulated',
  UNSUPPORTED: 'unsupported',
} as const;
export type Support = (typeof Support)[keyof typeof Support];

/** 能力名闭集。与 Java 侧 `Capability` 枚举一一对应。 */
export const Capability = {
  NULLS_ORDERING: 'nullsOrdering',
  CASE_INSENSITIVE_MATCH: 'caseInsensitiveMatch',
  FILTERED_MEASURE: 'filteredMeasure',
  COMPARE_PERIOD: 'comparePeriod',
  SCOPE_ALL: 'scopeAll',
  TIME_FILL: 'timeFill',
  OR_PREDICATE: 'orPredicate',
  NOT_PREDICATE: 'notPredicate',
  CURSOR_PAGINATION: 'cursorPagination',
} as const;
export type Capability = (typeof Capability)[keyof typeof Capability];

export const DialectName = { MYSQL: 'mysql', MAXCOMPUTE: 'maxcompute' } as const;
export type DialectName = (typeof DialectName)[keyof typeof DialectName];

// ---------------------------------------------------------------- 字面量

export interface Literal {
  t: ValueType;
  /** `t: "null"` 时该键缺失；relative 时是 ISO-8601 duration。 */
  v?: string | number | boolean;
  /** 仅 relative。 */
  anchor?: string;
  /** 仅 relative，**必填** —— 跨时区的「昨天」是不同的一天。 */
  tz?: string;
}

/**
 * 区间边界。`null` = 显式无界；键整个缺失 = `BETWEEN_BOUND_MISSING`。
 * 因此这里是 `Literal | null` 而非 `Literal | undefined`。
 */
export type Bound = Literal | null;

// ---------------------------------------------------------------- 谓词

export const PredicateType = {
  AND: 'and',
  OR: 'or',
  NOT: 'not',
  EQ: 'eq',
  NE: 'ne',
  GT: 'gt',
  GTE: 'gte',
  LT: 'lt',
  LTE: 'lte',
  IN: 'in',
  NOT_IN: 'notIn',
  BETWEEN: 'between',
  IS_NULL: 'isNull',
  IS_NOT_NULL: 'isNotNull',
  LIKE: 'like',
  STARTS_WITH: 'startsWith',
  ENDS_WITH: 'endsWith',
} as const;
export type PredicateType = (typeof PredicateType)[keyof typeof PredicateType];

export interface AndOr {
  type: typeof PredicateType.AND | typeof PredicateType.OR;
  operands: Predicate[];
}
export interface Not {
  type: typeof PredicateType.NOT;
  operand: Predicate;
}
export interface Comparison {
  type: 'eq' | 'ne' | 'gt' | 'gte' | 'lt' | 'lte';
  field: string;
  value: Literal;
}
export interface InList {
  type: 'in' | 'notIn';
  field: string;
  values: Literal[];
}
export interface Between {
  type: 'between';
  field: string;
  lower: Bound;
  upper: Bound;
  lowerInclusive?: boolean;
  upperInclusive?: boolean;
}
export interface NullCheck {
  type: 'isNull' | 'isNotNull';
  field: string;
}
export interface TextMatch {
  type: 'like' | 'startsWith' | 'endsWith';
  field: string;
  pattern: string;
  escape?: string;
  ignoreCase?: boolean;
}
/**
 * 声明式扩展。`type` 以 `x:` 开头，元数与值类型由模型的 `operators` 声明。
 *
 * 类型写成模板字面量而不是 `string`，是为了让整个联合仍然可判别：
 * `type: string` 会吞掉 `'and'`、`'eq'` 这些核心名字，`node.type === 'and'`
 * 就再也收窄不出闭集的分支了 —— 判别式联合被一个宽类型毁掉是很隐蔽的一类退化。
 */
export type ExtensionOpName = `x:${string}`;

export interface Extension {
  type: ExtensionOpName;
  field: string;
  args?: Literal[];
}

export type Predicate =
  | AndOr
  | Not
  | Comparison
  | InList
  | Between
  | NullCheck
  | TextMatch
  | Extension;

// ---------------------------------------------------------------- 投影

export interface FillSpec {
  mode: 'zero' | 'null' | 'previous';
  /**
   * 缺口补到哪儿为止。省略等同 `queryBounds`。
   *
   * `queryBounds` 补到**请求的时间范围**两端，`dataBounds` 只补**实际有数据**的
   * 首尾之间。折线图上前者会在两头拖出一段零，后者干脆不显示那段时间 ——
   * 「这段时间没有业务」与「这段时间没有数据」是两回事。
   *
   * 这里此前是 `string`，与协议一致地不设限；而协议那边的取值只写在
   * proto 的注释里、零处执行，`range: "totalNonsense"` 一路绿灯。现在是封闭集合。
   */
  range?: 'queryBounds' | 'dataBounds';
}
export interface DimensionProjection {
  kind: typeof FieldKind.DIMENSION;
  field: string;
  as?: string;
  /** 时间截断。与 datePart 互斥 —— 两个都给，校验器报 DATE_PART_WITH_GRANULARITY。 */
  granularity?: Granularity;
  /** 时间抽取。与 granularity 互斥。 */
  datePart?: DatePart;
  fill?: FillSpec;
}
export interface CompareSpec {
  offset: string;
  forward?: boolean;
  output?: 'value' | 'delta' | 'ratio';
}
export interface MeasureProjection {
  kind: typeof FieldKind.MEASURE;
  measure: string;
  as?: string;
  agg?: Agg;
  scope?: Scope;
  where?: Predicate;
  compare?: CompareSpec;
}
export type Projection = DimensionProjection | MeasureProjection;

// ---------------------------------------------------------------- Query

export interface OrderBy {
  ref: string;
  direction?: Direction;
  nulls?: NullsOrder;
}
export interface Page {
  limit?: number;
  cursor?: string;
}
/** 三个字段全部必填 —— 成本可归集是硬要求，不是可选项。 */
export interface RequestContext {
  tenant?: string;
  actor?: string;
  purpose?: string;
}
export type HintValue = number | boolean | string;
export interface QueryOptions {
  waitMs?: number;
  timeoutMs?: number;
  maxBytesScanned?: number;
  hints?: Record<string, HintValue>;
}

export interface Query {
  model: string;
  select: Projection[];
  where?: Predicate;
  orderBy?: OrderBy[];
  page?: Page;
  context?: RequestContext;
  options?: QueryOptions;
}

// ---------------------------------------------------------------- 模型

export interface FieldSpec {
  name: string;
  kind: FieldKind;
  type: ValueType;
  displayName?: string;
  unit?: string;
  selectable: boolean;
  filterable: boolean;
  groupable?: boolean;
  temporal?: boolean;
  /** 默认拒绝：空数组 = 该字段不可用于任何过滤条件。 */
  allowedOps: string[];
  allowedAggs?: Agg[];
  defaultAgg?: Agg;
}

export interface OperatorSpec {
  name: string;
  arity: number;
  valueTypes: ValueType[];
  description?: string;
}

export interface HintSpec {
  name: string;
  type: 'int' | 'string' | 'bool';
  min?: number;
  max?: number;
  values?: string[];
  unit?: string;
  description?: string;
}

export interface EngineSpec {
  family: string;
  capabilities: Partial<Record<Capability, Support>>;
  hints: HintSpec[];
}

export interface ModelLimits {
  maxSize: number;
  maxOffset: number;
  timeoutMs: number;
  maxBytesScanned: number;
}

export interface ModelSpec {
  name: string;
  displayName?: string;
  weekStart?: string;
  /**
   * 一行代表什么 —— 哪几个字段唯一确定一行。用**字段名**表达。
   *
   * 与 `physical` / `rowFilter` 相反，它**会**出现在 GetModel 的响应里：
   * 它是建模声明不是存储细节，不泄漏物理信息，而调用方需要它才说得清
   * `countDistinct` 里「一个」是什么。
   *
   * 空数组表示模型没有声明粒度——不是错误，但依赖它的能力不可用。
   */
  grain: string[];
  executable: boolean;
  engine?: EngineSpec;
  /**
   * 画像是**模型自己声明的**，还是控制台按当前方言注入的。
   *
   * `hotel_trade` / `hotel_trade_part` 的模型文件里没有 engine 块 —— 那是刻意的，
   * 用来演示「无画像 ⇒ 能力检查整体关闭」。控制台为了能生成 SQL 给它们注入了画像，
   * 不把这件事说出来，界面就会把注入的当成声明的。
   */
  engineDeclared?: boolean;
  fields: FieldSpec[];
  operators?: OperatorSpec[];
  limits?: ModelLimits;
  /**
   * 模型声明了行级安全谓词 —— 只回一个布尔，**不回谓词本身**。
   * 客户端不该知道过滤的是哪个字段，但该知道自己看到的是被收窄过的数据。
   */
  hasRowFilter?: boolean;
  /**
   * 必须带裁剪条件的分区字段 —— **只有语义字段名**。
   *
   * 早先这里是整个 `physical` 段（表名、物理列名、日期格式都在里面），
   * 那是信息泄漏：客户端不该知道底下是哪张表、哪个分区列。
   * 前端要的本来也只是「哪个字段必须带条件」。
   */
  partitionFilterRequired?: string[];
}

export interface ModelSummary {
  name: string;
  displayName?: string;
  engineFamily?: string;
  engineDeclared?: boolean;
  fieldCount: number;
  executable: boolean;
}

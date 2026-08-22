/** 控制台 HTTP 契约的 TypeScript 映射。逐条对应 web/API.md。 */

import type {
  DialectName,
  EngineSpec,
  FieldKind,
  ModelSpec,
  ModelSummary,
  Query,
  ValueType,
} from '../protocol/types';

/**
 * `category` 的取值由后端定，前端不做闭集假设。
 *
 * API.md §4 说它是 `structural | semantic`，实测返回的是 `INVALID_REQUEST`。
 * 这里用宽类型接住 —— 前端不靠它分趟，分趟的信息在 code 里。
 */
export interface Violation {
  code: string;
  category?: string;
  message: string;
  /** JSON Pointer，与 `ast.pointer` 同一坐标系。 */
  target: string;
  retryable?: boolean;
}

/**
 * 告警**与违规不同形**：只有三个字段。
 *
 * 没有 `category`，也没有 `retryable` —— 告警不是错误，没有「该不该重试」
 * 这回事。前端因此不能把两者当同一个类型糊在一起用。
 */
export interface Warning {
  code: string;
  target: string;
  message: string;
}

/** 违规与告警都带 JSON Pointer，定位逻辑对两者一视同仁。 */
export type Diagnostic = Violation | Warning;

export interface HealthResponse {
  status: string;
  mysql: boolean;
  /** 老版本服务端还回这个；方言清单现在由 /api/engines 唯一提供。 */
  dialects?: string[];
}

export interface ModelsResponse {
  models: ModelSummary[];
}

export interface ValidateResponse {
  valid: boolean;
  violations: Violation[];
  warnings: Warning[];
  /** 校验不过时为 null —— 没算出指纹，不是算出了一个空指纹。 */
  queryHash: string | null;
}

export const AstNodeKind = {
  QUERY: 'Query',
  SELECT: 'Select',
  DIMENSION: 'Dimension',
  MEASURE: 'Measure',
  WHERE: 'Where',
  AND: 'And',
  OR: 'Or',
  NOT: 'Not',
  COMPARISON: 'Comparison',
  IN_LIST: 'InList',
  BETWEEN: 'Between',
  NULL_CHECK: 'NullCheck',
  TEXT_MATCH: 'TextMatch',
  EXTENSION: 'Extension',
  ORDER_BY: 'OrderBy',
  ORDER_TERM: 'OrderTerm',
  PAGE: 'Page',
  CONTEXT: 'Context',
  OPTIONS: 'Options',
} as const;
export type AstNodeKind = (typeof AstNodeKind)[keyof typeof AstNodeKind];

/**
 * 谓词落 WHERE 还是 HAVING **由字段是不是聚合结果推导**，不由调用方标记。
 * 这个字段是 AST 视图最值得展示的东西。
 */
export const Clause = { WHERE: 'WHERE', HAVING: 'HAVING' } as const;
export type Clause = (typeof Clause)[keyof typeof Clause];

export interface AstNode {
  node: AstNodeKind;
  label: string;
  pointer: string;
  field?: string | null;
  fieldKind?: FieldKind | null;
  valueType?: ValueType | null;
  clause?: Clause | null;
  detail?: Record<string, unknown>;
  children?: AstNode[];
}

export interface AstResponse {
  ok: boolean;
  violations: Violation[];
  warnings?: Warning[];
  queryHash: string | null;
  ast: AstNode | null;
}

export interface SqlParameter {
  index: number;
  value: string;
  javaType: string;
}

export interface SqlPlan {
  preamble?: string;
  sql: string;
  parameters: SqlParameter[];
  /** 后端拼好的展示串（preamble + sql）。**参数不回填** —— 见 API.md §6.2。 */
  display?: string;
}

export interface ExplainResponse {
  valid: boolean;
  violations: Violation[];
  warnings: Warning[];
  queryHash: string | null;
  /** 行级安全谓词是否被注入。 */
  rowFilterApplied: boolean;
  /**
   * 注入行级安全之后的查询，形状同 §5 的 `ast`。SQL 是从**它**生成的。
   *
   * 注意它的 pointer **不是请求的坐标系** —— 注入把原来的 where 往下推了一层，
   * 请求里的 `/where/operands/0` 在这里变成 `/where/operands/0/operands/0`。
   * 所以这棵树只读，不参与构建器的反向高亮。
   */
  hardenedAst: AstNode | null;
  /** `valid:false` 时为 null —— 校验不过就没有 SQL。 */
  sql: SqlPlan | null;
}

export const QueryStatus = {
  SUCCEEDED: 'SUCCEEDED',
  FAILED: 'FAILED',
  RUNNING: 'RUNNING',
} as const;
export type QueryStatus = (typeof QueryStatus)[keyof typeof QueryStatus];

export interface ColumnSchema {
  name: string;
  kind: FieldKind;
  type: ValueType;
  unit?: string | null;
  displayName?: string | null;
  /**
   * decimal 列实际送出的小数位数；`null` 表示**说不清**（不是 decimal、整列 NULL、
   * 或各行标度不一致）。刻意是 `number | null` 而不是 `number` ——
   * 「标度 0」与「不知道标度」是两件事。
   *
   * 同一条 `AVG(gmv)`，MySQL 送 6 位、Postgres 送 16 位，数学值相同字符串不同。
   * 协议不钉死标度，要求结果自述，展示层据此决定要不要再舍入。
   */
  scale?: number | null;
  /** 该引擎需要舍入时的模式（`"HALF_UP"` 等）。由方言声明，JDBC 不提供这个信息。 */
  roundingMode?: string | null;
}

/** 列式。`schema[i]` / `columns[i]` / 请求的 `select[i]` 按下标对齐。 */
export interface ResultColumn {
  values: string[];
  nulls: boolean[];
}

export interface QueryError {
  code: string;
  message: string;
  target?: string;
  queryId?: string;
}

export interface QueryResponse {
  queryId: string;
  queryHash: string | null;
  /**
   * 这份结果是**按哪一版模型**算出来的。
   *
   * `queryHash` 覆盖的是**请求**：模型改了关系声明、换了物理绑定，同一个请求
   * 还是同一个请求，指纹不变 —— 而结果会变。所以缓存键是
   * `(queryHash, modelVersion)`，只按 `queryHash` 分键会在模型改完之后命中旧结果。
   *
   * **`null` 是有意义的**：模型从文件加载的部署给不出版本，意思是
   * 「说不出模型是哪一版」，那时**不能**按模型版本分键。
   * 与 `stats.bytesScanned` 可空是同一条 —— 编一个会让缓存以为自己安全。
   */
  modelVersion: string | null;
  status: QueryStatus;
  schema: ColumnSchema[];
  columns: ResultColumn[];
  stats: QueryStats;
  /**
   * 校验失败时的**全部**问题；引擎故障或成功时为空数组。
   *
   * 不再是可选的：控制台此前把这个键写死成空数组，因为它自己另外跑了一遍
   * 校验器，压根没读信封里的那一份。现在它来自 `submit` 的响应，恒存在。
   *
   * 不变量：非空时 `violations[0]` 就是 `error`。只读 `error` 的调用方
   * 仍然拿得到东西，两处不会讲两个不同的故事。
   */
  violations: Violation[];
  warnings: Warning[];
  /** 头条错误。引擎故障（超时、SQL 被拒）天然只有一条。 */
  error: QueryError | null;
  sql: SqlPlan | null;
}

export interface QueryStats {
  rowCount: number;
  elapsedMs: number;
  /**
   * 扫描字节数。**`null` 表示不知道，不是 0。**
   *
   * 这个字段此前恒为 0 —— 没有任何执行器真的量过。于是「扫了 0 字节」与
   * 「不知道扫了多少」在结构上是同一个值，任何基于它的成本闸门都会一律放行。
   *
   * 界面上 `null` 该显示「—」而不是「0 B」：后者会让人以为这是个不花钱的查询。
   */
  bytesScanned: number | null;
  /** 结果被截断。`truncatedBy` 说明是被谁截的（requestLimit / 模型上限 / …）。 */
  truncated?: boolean;
  truncatedBy?: string | null;
  /** 非空表示还有下一页：塞回 `page.cursor` 就是翻页。满页才给游标。 */
  nextCursor?: string | null;
}

export interface FieldValue {
  /** null 是一个真的取值（`channel` 有两行是 NULL），不是「没拿到」。 */
  value: string | null;
}
export interface FieldValuesResponse {
  values: FieldValue[];
  truncated: boolean;
}

export interface CompactResponse {
  ok: boolean;
  violations: Violation[];
  warnings?: Warning[];
  query: Query | null;
  /**
   * 由后端算。与「把这个 query 当规范形式提交给 /api/validate」得到的是
   * 同一个值 —— 后端两条不同路径各算一次得到同一个指纹，这才是证据。
   * 前端不再自己补算一遍。
   */
  queryHash?: string | null;
}

export interface EnginesResponse {
  engines: EngineSpec[];
}

/** 控制台需要的全部后端能力。mock 与 HTTP 各实现一份。 */
export interface SqpApi {
  health(): Promise<HealthResponse>;
  models(): Promise<ModelsResponse>;
  /** `dialect` 影响未声明引擎画像的模型解析出哪一份能力。 */
  model(name: string, dialect: DialectName): Promise<ModelSpec>;
  validate(query: Query): Promise<ValidateResponse>;
  ast(query: Query, dialect: DialectName): Promise<AstResponse>;
  explain(query: Query, dialect: DialectName): Promise<ExplainResponse>;
  runQuery(query: Query, dialect: DialectName): Promise<QueryResponse>;
  /**
   * `actor` 参与行级安全。不带的话联想出来的候选值会超出该主体实际能看到的
   * 范围 —— 用户会选中一个筛完之后零行的值，而那看起来像「数据没了」。
   */
  fieldValues(
    model: string,
    field: string,
    prefix: string,
    context?: { actor?: string; tenant?: string },
  ): Promise<FieldValuesResponse>;
  compact(model: string, queryString: string): Promise<CompactResponse>;
  engines(): Promise<EnginesResponse>;
}

/** 403 / 404 / 503 这类「越过声明边界」的传输层结果。 */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = 'ApiError';
  }
}

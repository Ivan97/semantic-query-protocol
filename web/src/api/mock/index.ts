/**
 * mock 后端 —— 按 web/API.md 逐个端点造符合契约的响应。
 *
 * 整个目录只被 `src/api/index.ts` 里的一处 dynamic import 引用。
 * `VITE_ENABLE_MOCK=0` 时那个分支是死代码，Rollup 会把这个 chunk 整个摇掉。
 */

import { pruneForWire, queryHash } from '../../protocol/canonical';
import type { DialectName, ModelSpec, Predicate, Query } from '../../protocol/types';
import { FieldKind, PredicateType } from '../../protocol/types';
import { aliasOf } from '../../protocol/mutate';
import { ApiError, QueryStatus } from '../types';
import type {
  AstResponse,
  ColumnSchema,
  CompactResponse,
  EnginesResponse,
  ExplainResponse,
  FieldValuesResponse,
  HealthResponse,
  ModelsResponse,
  QueryResponse,
  ResultColumn,
  SqlPlan,
  SqpApi,
  ValidateResponse,
  Violation,
} from '../types';
import { buildAst } from './ast';
import { desugar } from './compact';
import { MOCK_ENGINES } from './engines';
import { evaluate } from './engine';
import {
  defaultDialectOf,
  fieldOf,
  findModel,
  MOCK_MODELS,
  resolveModel,
} from './models';
import { cell, SEED_ROWS } from './seed';
import { buildSql } from './sql';
import { semanticPass, structuralPass, warningsFor } from './validate';

/** mock 假设数据库是通的。真实后端会如实汇报容器状态。 */
const MYSQL_UP = true;
const LATENCY_MS = 120;

const EMPTY_STATS = {
  rowCount: 0,
  elapsedMs: 0,
  // mock 同样没量过字节 —— null = 不知道。发 0 的话，mock 会比真后端更「自信」
  bytesScanned: null,
  truncated: false,
  truncatedBy: null,
  nextCursor: null,
};

function delay<T>(value: T): Promise<T> {
  return new Promise((resolve) => setTimeout(() => resolve(value), LATENCY_MS));
}

function mustFindModel(name: string, dialect?: DialectName): ModelSpec {
  const model = findModel(name);
  if (!model) throw new ApiError(404, 'MODEL_NOT_FOUND', `模型 "${name}" 不存在。`);
  return resolveModel(model, dialect ?? defaultDialectOf(model));
}

// ---------------------------------------------------------------- 行级安全

/**
 * 行级安全谓词。声明在模型上，任何走该模型的查询都必然带上 ——
 * **漏配的是模型，不是调用点**。它不出现在 GetModel 的响应里（那里只有
 * `hasRowFilter` 一个布尔），用户只在 explain 的 `hardenedAst` 里看见
 * 它已经被 AND 进去了。
 *
 * 策略与 ConsoleServer 的演示策略一致：`actor` 形如 `seller:<商家名>` 时
 * 自动 AND 上 `seller_nick = <商家名>`。
 */
const ACTOR_SELLER_PREFIX = 'seller:';

function rowFilterFor(query: Query, model: ModelSpec): Predicate | null {
  if (!fieldOf(model, 'seller_nick')) return null;
  const actor = query.context?.actor ?? '';
  if (!actor.startsWith(ACTOR_SELLER_PREFIX)) return null;
  return {
    type: PredicateType.EQ,
    field: 'seller_nick',
    value: { t: 'string', v: actor.slice(ACTOR_SELLER_PREFIX.length) },
  };
}

function harden(query: Query, model: ModelSpec): { hardened: Query; applied: boolean } {
  const filter = rowFilterFor(query, model);
  if (!filter) return { hardened: query, applied: false };
  // 顺序与后端一致：原查询在前，注入的谓词在后。这也意味着 hardened 的
  // pointer 与请求的不是同一个坐标系 —— 原来的 /where 被推到了 /where/operands/0。
  const where: Predicate = query.where
    ? { type: PredicateType.AND, operands: [query.where, filter] }
    : filter;
  return { hardened: { ...query, where }, applied: true };
}

// ---------------------------------------------------------------- 校验

interface Verdict {
  valid: boolean;
  violations: Violation[];
  warnings: Violation[];
}

/** 两趟。结构趟报错就不跑语义趟 —— 此时 AST 残缺，推导出的指针会对不上。 */
function verdictFor(query: Query, model: ModelSpec): Verdict {
  const structural = structuralPass(query);
  if (structural.length > 0) return { valid: false, violations: structural, warnings: [] };
  const semantic = semanticPass(query, model);
  return {
    valid: semantic.length === 0,
    violations: semantic,
    warnings: warningsFor(query, model),
  };
}

// ---------------------------------------------------------------- 结果集

function schemaFor(query: Query, model: ModelSpec): ColumnSchema[] {
  return query.select.map((projection) => {
    const name = projection.kind === FieldKind.MEASURE ? projection.measure : projection.field;
    const spec = fieldOf(model, name);
    return {
      name: aliasOf(projection),
      kind: projection.kind,
      type: spec?.type ?? 'string',
      unit: spec?.unit ?? null,
      displayName: spec?.displayName ?? null,
    };
  });
}

function transpose(rows: { cells: (string | number | null)[] }[], width: number): ResultColumn[] {
  const columns: ResultColumn[] = Array.from({ length: width }, () => ({ values: [], nulls: [] }));
  for (const row of rows) {
    for (let i = 0; i < width; i += 1) {
      const value = row.cells[i] ?? null;
      const column = columns[i];
      if (!column) continue;
      // 值统一以字符串承载，类型看 schema[i].type。null 时 values[i] 无意义。
      column.values.push(value === null ? '' : String(value));
      column.nulls.push(value === null);
    }
  }
  return columns;
}

// ---------------------------------------------------------------- API

export const mockApi: SqpApi = {
  // 只回连通性。方言清单由 /api/engines 唯一提供 —— 两处各有一份迟早会漂移。
  health: () => delay<HealthResponse>({ status: 'ok', mysql: MYSQL_UP }),

  models: () =>
    delay<ModelsResponse>({
      models: MOCK_MODELS.map((m) => ({
        name: m.name,
        displayName: m.displayName,
        // 模型没声明画像时，这里是控制台按方言注入的那一个 ——
        // engineDeclared 负责把这件事说出来。
        engineFamily: resolveModel(m, defaultDialectOf(m)).engine?.family,
        engineDeclared: m.engineDeclared === true,
        fieldCount: m.fields.length,
        executable: m.executable,
      })),
    }),

  model: (name, dialect) => delay(mustFindModel(name, dialect)),

  async validate(query: Query): Promise<ValidateResponse> {
    const model = mustFindModel(query.model);
    const wire = pruneForWire(query);
    const verdict = verdictFor(wire, model);
    // 校验不过就没有指纹 —— 不是算出了一个空指纹，是压根没算。
    return delay({
      ...verdict,
      queryHash: verdict.valid ? await queryHash(wire) : null,
    });
  },

  async ast(query: Query, dialect: DialectName): Promise<AstResponse> {
    const model = mustFindModel(query.model, dialect);
    const wire = pruneForWire(query);
    const structural = structuralPass(wire);
    // ok:false 时 ast 为 null —— 结构趟失败，AST 压根没建起来。
    if (structural.length > 0) {
      return delay({ ok: false, violations: structural, warnings: [], queryHash: null, ast: null });
    }
    return delay({
      ok: true,
      violations: [],
      warnings: warningsFor(wire, model),
      queryHash: await queryHash(wire),
      ast: buildAst(wire, model),
    });
  },

  async explain(query: Query, dialect: DialectName): Promise<ExplainResponse> {
    const model = mustFindModel(query.model, dialect);
    const wire = pruneForWire(query);
    const verdict = verdictFor(wire, model);

    // 校验不过就没有 SQL。不存在「先生成再检查」的顺序。
    if (!verdict.valid) {
      return delay({
        valid: false,
        violations: verdict.violations,
        warnings: verdict.warnings,
        queryHash: null,
        rowFilterApplied: false,
        hardenedAst: null,
        sql: null,
      });
    }

    const { hardened, applied } = harden(wire, model);
    return delay({
      valid: true,
      violations: [],
      warnings: verdict.warnings,
      queryHash: await queryHash(wire),
      rowFilterApplied: applied,
      hardenedAst: buildAst(hardened, model),
      sql: buildSql(hardened, model, dialect),
    });
  },

  async runQuery(query: Query, dialect: DialectName): Promise<QueryResponse> {
    const model = mustFindModel(query.model, dialect);
    const wire = pruneForWire(query);
    const verdict = verdictFor(wire, model);
    const hash = verdict.valid ? await queryHash(wire) : null;
    const queryId = `q_${(hash ?? 'sha256:00000000').slice(7, 15)}`;

    if (!verdict.valid) {
      const first = verdict.violations[0];
      return delay({
        queryId,
        queryHash: hash,
        // mock 没有模型存储，模型来自一份静态 fixture ——【说不出版本】，
        // 那就是 null。编一个会让缓存以为自己能按模型版本安全分键。
        modelVersion: null,
        status: QueryStatus.FAILED,
        schema: [],
        columns: [],
        stats: EMPTY_STATS,
        violations: verdict.violations,
        warnings: verdict.warnings,
        error: {
          code: first?.code ?? 'VALIDATION_FAILED',
          message: first?.message ?? '校验未通过。',
          target: first?.target ?? '',
          queryId,
        },
        sql: null,
      });
    }

    // 模型不可执行是**环境问题不是查询的问题** —— 走 503，不是一个 FAILED 响应。
    // 混成 FAILED 会让调用方以为自己的查询有毛病，去改一个没错的东西。
    if (!model.executable) {
      throw new ApiError(
        503,
        'MODEL_NOT_EXECUTABLE',
        `模型 "${model.name}" 没有对应的物理表，只能校验与预览 SQL。`,
      );
    }

    const { hardened } = harden(wire, model);
    const { rows, truncated, truncatedBy, nextCursor } = evaluate(hardened, model);
    const schema = schemaFor(wire, model);
    const sql: SqlPlan = buildSql(hardened, model, dialect);

    return delay({
      queryId,
      queryHash: hash,
      modelVersion: null,   // 同上：mock 说不出模型是哪一版
      status: QueryStatus.SUCCEEDED,
      schema,
      columns: transpose(rows, schema.length),
      stats: {
        rowCount: rows.length,
        // 满页才给游标 —— 不满页说明后面没有了，给一个游标只会诱导多打一次空翻页。
        truncated,
        truncatedBy,
        nextCursor,
        bytesScanned: null,
        elapsedMs: 12,
      },
      // 成功时恒为空数组，不是省略 —— 调用方不必区分「没有问题」与「没这个字段」
      violations: [],
      warnings: verdict.warnings,
      error: null,
      sql,
    });
  },

  fieldValues(
    modelName: string,
    field: string,
    prefix: string,
    context?: { actor?: string; tenant?: string },
  ): Promise<FieldValuesResponse> {
    const model = mustFindModel(modelName);
    const spec = fieldOf(model, field);
    if (!spec) throw new ApiError(404, 'FIELD_NOT_FOUND', `字段 "${field}" 不存在。`);
    // 不可筛选的字段不该能被联想出值来 —— 那等于旁路了 allowedOps 的声明。
    if (!spec.filterable || !spec.selectable) {
      throw new ApiError(403, 'FIELD_NOT_FILTERABLE', `字段 "${field}" 声明为不可筛选或不可选。`);
    }
    // 候选值本质是一次 GROUP BY。不可分组的字段列出「所有取值」
    // 等于把该列整列倒出来，那不是联想。
    if (spec.groupable === false) {
      throw new ApiError(403, 'FIELD_NOT_GROUPABLE', `字段 "${field}" 不可分组，无法给出候选值。`);
    }
    // 前缀联想就是 startsWith。字段没声明这个运算符就不该有前缀联想 ——
    // 联想接口能做的操作不该超过该字段声明允许的操作。
    if (prefix && !spec.allowedOps.includes('startsWith')) {
      throw new ApiError(
        403,
        'OP_NOT_ALLOWED_ON_FIELD',
        `字段 "${field}" 不允许 startsWith，因此不提供前缀联想。不带 prefix 可以取整值列表。`,
      );
    }
    if (!model.executable) {
      throw new ApiError(503, 'MODEL_NOT_EXECUTABLE', `模型 "${model.name}" 没有可执行的物理表。`);
    }

    // 走的是与 /api/query 相同的语义：一次按该维度的分组，按取值升序。
    //
    // 【行级安全同样生效】。后端是靠让这个端点走 ValidatingQueryService 拿到的，
    // mock 这边要手动对齐 —— 不对齐的话，mock 会列出该主体根本看不到的取值，
    // 而这恰恰是这套协议最想演示的那条边界。
    const onlySeller = context?.actor?.startsWith(ACTOR_SELLER_PREFIX)
      ? context.actor.slice(ACTOR_SELLER_PREFIX.length)
      : null;

    const distinct = new Set<string>();
    for (const row of SEED_ROWS) {
      if (onlySeller && String(cell(row, 'seller_nick')) !== onlySeller) continue;
      const value = cell(row, field);
      if (value === null) continue;
      const text = String(value);
      if (prefix && !text.startsWith(prefix)) continue;
      distinct.add(text);
    }
    const values = [...distinct].sort().map((value) => ({ value }));

    return delay({ values: values.slice(0, 50), truncated: values.length > 50 });
  },

  async compact(modelName: string, queryString: string): Promise<CompactResponse> {
    const model = mustFindModel(modelName);
    const result = desugar(model, queryString);
    const response: CompactResponse = {
      ok: result.ok,
      violations: result.violations,
      query: result.query,
    };
    // 契约 §9 的示例里没有 queryHash，但正文要求前端展示「两边哈希相同」。
    if (result.query) response.queryHash = await queryHash(result.query);
    return delay(response);
  },

  engines: () => delay<EnginesResponse>({ engines: MOCK_ENGINES }),
};

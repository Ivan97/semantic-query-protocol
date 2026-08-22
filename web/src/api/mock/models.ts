/**
 * 模型 fixture —— 字段能力抄自 `conformance/model.hotel_trade*.json`，
 * 其余（`executable` / `engine` / `hasRowFilter`）对齐 ConsoleServer 的实测响应。
 *
 * 对齐过一遍真实后端：三个模型都绑了引擎画像，`hotel_trade_part` 也是
 * mysql + executable，物理表是 `fliggy_dw.dwd_htl_trade_di`。
 */

import type {
  DialectName,
  EngineSpec,
  FieldSpec,
  ModelSpec,
  OperatorSpec,
} from '../../protocol/types';
import { MAXCOMPUTE_ENGINE, MYSQL_ENGINE } from './engines';

const GEO_OPERATOR: OperatorSpec = {
  name: 'x:geo:within',
  arity: 2,
  valueTypes: ['decimal', 'decimal'],
  description: '以给定坐标为中心的半径范围内',
};

const LIMITS = {
  maxSize: 1000,
  maxOffset: 100000,
  timeoutMs: 120000,
  maxBytesScanned: 500000000000,
};

/**
 * 后端把 `allowedOps` / `allowedAggs` 排序后输出 —— 集合的迭代顺序不该泄漏成
 * UI 上的按钮顺序抖动。mock 跟着排，两边的下拉顺序才一致。
 */
function sorted(fields: FieldSpec[]): FieldSpec[] {
  return fields.map((f) => ({
    ...f,
    allowedOps: [...f.allowedOps].sort(),
    ...(f.allowedAggs ? { allowedAggs: [...f.allowedAggs].sort() } : {}),
  }));
}

function baseFields(): FieldSpec[] {
  return sorted([
    {
      name: 'seller_id',
      kind: 'dimension',
      type: 'int',
      selectable: true,
      filterable: true,
      groupable: true,
      allowedOps: ['eq', 'ne', 'in', 'notIn'],
    },
    {
      name: 'seller_nick',
      kind: 'dimension',
      type: 'string',
      displayName: '商家',
      selectable: true,
      filterable: true,
      groupable: true,
      allowedOps: ['eq', 'in', 'startsWith'],
    },
    {
      name: 'city',
      kind: 'dimension',
      type: 'string',
      selectable: true,
      filterable: true,
      groupable: true,
      allowedOps: ['eq', 'in', 'notIn'],
    },
    {
      // 只允许精确匹配 —— 不给 like，防止有人用 `138%` 扫库。
      name: 'mobile',
      kind: 'dimension',
      type: 'string',
      selectable: true,
      filterable: true,
      groupable: false,
      allowedOps: ['eq', 'in'],
    },
    {
      name: 'channel',
      kind: 'dimension',
      type: 'string',
      selectable: true,
      filterable: true,
      groupable: true,
      allowedOps: ['eq', 'in', 'isNull', 'isNotNull'],
    },
    {
      name: 'member_level',
      kind: 'dimension',
      type: 'string',
      selectable: true,
      filterable: true,
      groupable: true,
      allowedOps: ['eq', 'in'],
    },
    {
      name: 'order_time',
      kind: 'dimension',
      type: 'date',
      selectable: true,
      filterable: true,
      groupable: true,
      temporal: true,
      allowedOps: ['eq', 'gt', 'gte', 'lt', 'lte', 'between'],
    },
    {
      name: 'note',
      kind: 'dimension',
      type: 'string',
      selectable: true,
      filterable: true,
      groupable: false,
      allowedOps: ['like', 'startsWith'],
    },
    {
      name: 'geo_point',
      kind: 'dimension',
      type: 'string',
      selectable: true,
      filterable: true,
      groupable: false,
      allowedOps: ['x:geo:within'],
    },
    {
      // 字段存在，但协议不让你碰。UI 要显式画出禁用态，不能藏起来。
      name: 'audit_note',
      kind: 'dimension',
      type: 'string',
      selectable: false,
      filterable: false,
      groupable: false,
      allowedOps: [],
    },
    {
      name: 'gmv',
      kind: 'measure',
      type: 'decimal',
      unit: 'CNY',
      displayName: '成交金额',
      selectable: true,
      filterable: true,
      allowedAggs: ['sum', 'avg', 'max'],
      defaultAgg: 'sum',
      allowedOps: ['gt', 'gte', 'lt', 'lte', 'between'],
    },
    {
      name: 'book_quantity',
      kind: 'measure',
      type: 'int',
      selectable: true,
      filterable: true,
      allowedAggs: ['sum'],
      defaultAgg: 'sum',
      allowedOps: ['gt', 'gte'],
    },
    {
      name: 'internal_cost',
      kind: 'measure',
      type: 'decimal',
      selectable: false,
      filterable: false,
      allowedAggs: [],
      allowedOps: [],
    },
  ]);
}

function withEngine(spec: Omit<ModelSpec, 'engine'>, engine?: EngineSpec): ModelSpec {
  // engineDeclared 记录的是「模型文件自己声明了吗」，与后面注入与否无关。
  return engine ? { ...spec, engine, engineDeclared: true } : { ...spec, engineDeclared: false };
}

export const MOCK_MODELS: ModelSpec[] = [
  withEngine(
    {
      name: 'hotel_trade',
      grain: ['mobile'],
      displayName: '酒店交易',
      weekStart: 'monday',
      executable: true,
      // 实测后端回 false：这个模型没有**声明式**的行级安全谓词，
      // 收窄来自 actor 策略（见 mock/index.ts 的 rowFilterFor）。
      // 两者都会让 explain 的 rowFilterApplied 为 true —— 见 README 的契约异议。
      hasRowFilter: false,
      fields: baseFields(),
      operators: [GEO_OPERATOR],
      limits: LIMITS,
    },
  ),
  withEngine(
    {
      name: 'hotel_trade_mc',
      grain: ['mobile'],
      displayName: '酒店交易（MaxCompute）',
      weekStart: 'monday',
      // 没有对应的物理表：只能校验与预览 SQL，不能执行。
      executable: false,
      fields: baseFields(),
      operators: [GEO_OPERATOR],
      limits: LIMITS,
    },
    MAXCOMPUTE_ENGINE,
  ),
  withEngine(
    {
      name: 'hotel_trade_part',
      grain: ['mobile'],
      displayName: '酒店交易（分区表）',
      weekStart: 'monday',
      executable: true,
      fields: baseFields().map((f) =>
        f.name === 'order_time'
          ? {
              ...f,
              allowedOps: [
                'between',
                'eq',
                'gt',
                'gte',
                'isNotNull',
                'isNull',
                'lt',
                'lte',
                'ne',
                'notIn',
              ],
            }
          : f,
      ),
      operators: [GEO_OPERATOR],
      limits: LIMITS,
      // 只回语义字段名。物理绑定（表名 / 列名 / 日期格式）是 mock 自己
      // 扮演后端时才需要的东西，见 PHYSICAL —— 它不会出现在响应里。
      partitionFilterRequired: ['order_time'],
    },
  ),
];

/**
 * 物理绑定 —— **不出现在任何响应里**。
 *
 * 客户端不该知道底下是哪张表、哪个分区列、日期落成什么格式。
 * mock 需要它只是因为它同时扮演着「生成 SQL 的那一层」。
 */
export interface PhysicalBinding {
  table: string;
  partitionKeys: { field: string; column: string; format: string }[];
}

const PHYSICAL: Record<string, PhysicalBinding> = {
  hotel_trade_part: {
    table: 'fliggy_dw.dwd_htl_trade_di',
    partitionKeys: [{ field: 'order_time', column: 'ds', format: 'yyyyMMdd' }],
  },
};

export function physicalOf(model: ModelSpec): PhysicalBinding | undefined {
  return PHYSICAL[model.name];
}

/**
 * 按方言解析模型 —— 与 ConsoleServer 的 `Catalog.withEngine` 同一条规则：
 * 模型自己声明了画像就不覆盖（`hotel_trade_mc` 是 MaxCompute 模型，
 * 盖上 MySQL 画像会让它凭空获得 caseInsensitiveMatch，而它真的不支持）；
 * 没声明的按当前方言注入，并把 `engineDeclared:false` 如实带出去。
 */
export function resolveModel(model: ModelSpec, dialect: DialectName): ModelSpec {
  if (model.engineDeclared) return model;
  return { ...model, engine: dialect === 'maxcompute' ? MAXCOMPUTE_ENGINE : MYSQL_ENGINE };
}

/** 模型的默认方言：声明了就用声明的，否则 mysql（本地能真跑的那个）。 */
export function defaultDialectOf(model: ModelSpec): DialectName {
  return model.engineDeclared && model.engine?.family === 'maxcompute' ? 'maxcompute' : 'mysql';
}

export function findModel(name: string): ModelSpec | undefined {
  return MOCK_MODELS.find((m) => m.name === name);
}

export function fieldOf(model: ModelSpec, name: string): FieldSpec | undefined {
  return model.fields.find((f) => f.name === name);
}

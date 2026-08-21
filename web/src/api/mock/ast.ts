/**
 * AST 构建 —— 重点在 `clause`。
 *
 * 一个谓词落 WHERE 还是 HAVING，**由字段是不是聚合结果推导**，不由调用方标记。
 * 这里就是那条推导的全部实现：叶子看字段的 kind，逻辑节点看子节点是否一致。
 * 调用方在请求里找不到任何可以影响这个结果的开关 —— 这正是设计意图。
 */

import { describeLiteral } from '../../protocol/literal';
import { aliasOf } from '../../protocol/mutate';
import { join, ROOT } from '../../protocol/pointer';
import type { Literal, ModelSpec, Predicate, Projection, Query } from '../../protocol/types';
import { FieldKind, PredicateType } from '../../protocol/types';
import { fieldOf } from './models';
import type { AstNode, Clause } from '../types';
import { AstNodeKind, Clause as ClauseEnum } from '../types';

export function buildAst(query: Query, model: ModelSpec): AstNode {
  const children: AstNode[] = [selectNode(query, model)];
  if (query.where) children.push(whereNode(query.where, model));
  if (query.orderBy && query.orderBy.length > 0) children.push(orderByNode(query));
  if (query.page) children.push(pageNode(query));
  if (query.context) children.push(contextNode(query));
  if (query.options) children.push(optionsNode(query));

  return {
    node: AstNodeKind.QUERY,
    label: model.name,
    pointer: ROOT,
    field: null,
    fieldKind: null,
    valueType: null,
    clause: null,
    children,
  };
}

function selectNode(query: Query, model: ModelSpec): AstNode {
  return {
    node: AstNodeKind.SELECT,
    label: `${query.select.length} 列`,
    pointer: join(ROOT, 'select'),
    clause: null,
    children: query.select.map((p, i) => projectionNode(p, i, model)),
  };
}

function projectionNode(projection: Projection, index: number, model: ModelSpec): AstNode {
  const at = join(ROOT, 'select', index);
  const alias = aliasOf(projection);

  if (projection.kind === FieldKind.MEASURE) {
    const spec = fieldOf(model, projection.measure);
    const agg = projection.agg ?? spec?.defaultAgg ?? 'sum';
    const children: AstNode[] = [];
    if (projection.where) {
      // filtered measure：条件作用在明细行上，所以是 WHERE 侧的语义。
      children.push(predicateNode(projection.where, join(at, 'where'), model));
    }
    return {
      node: AstNodeKind.MEASURE,
      label: `${agg.toUpperCase()}(${projection.measure}) AS ${alias}`,
      pointer: at,
      field: projection.measure,
      fieldKind: FieldKind.MEASURE,
      valueType: spec?.type ?? null,
      clause: null,
      detail: {
        as: alias,
        agg,
        aggExplicit: projection.agg !== undefined,
        scope: projection.scope ?? 'page',
      },
      children,
    };
  }

  const spec = fieldOf(model, projection.field);
  const granularity = projection.granularity;
  const datePart = projection.datePart;
  // 截断与抽取互斥，标签里只会出现一个
  const bucket = granularity ?? datePart;
  return {
    node: AstNodeKind.DIMENSION,
    label: bucket
      ? `${projection.field}:${bucket} AS ${alias}`
      : `${projection.field} AS ${alias}`,
    pointer: at,
    field: projection.field,
    fieldKind: FieldKind.DIMENSION,
    // 抽出来的是整数，不是那个字段声明的 date/timestamp
    valueType: datePart ? 'int' : (spec?.type ?? null),
    clause: null,
    detail: granularity ? { granularity } : datePart ? { datePart } : {},
    children: [],
  };
}

function whereNode(root: Predicate, model: ModelSpec): AstNode {
  const child = predicateNode(root, join(ROOT, 'where'), model);
  return {
    node: AstNodeKind.WHERE,
    label: '过滤条件',
    pointer: join(ROOT, 'where'),
    clause: child.clause ?? null,
    children: [child],
  };
}

/** 叶子的 clause：字段是聚合结果 → HAVING，否则 WHERE。 */
function clauseOfField(field: string, model: ModelSpec): Clause {
  return fieldOf(model, field)?.kind === FieldKind.MEASURE
    ? ClauseEnum.HAVING
    : ClauseEnum.WHERE;
}

/** 逻辑节点的 clause：子节点一致就继承，混合则为 null（引擎会把它拆开）。 */
function mergeClause(children: AstNode[]): Clause | null {
  const distinct = new Set(children.map((c) => c.clause ?? 'null'));
  if (distinct.size !== 1) return null;
  const only = [...distinct][0];
  return only === ClauseEnum.WHERE || only === ClauseEnum.HAVING ? only : null;
}

export function predicateNode(node: Predicate, at: string, model: ModelSpec): AstNode {
  if (node.type === PredicateType.AND || node.type === PredicateType.OR) {
    const children = node.operands.map((child, i) =>
      predicateNode(child, join(at, 'operands', i), model),
    );
    const empty = children.length === 0;
    return {
      node: node.type === PredicateType.AND ? AstNodeKind.AND : AstNodeKind.OR,
      // 空 operands 有定义：and → 恒真，or → 恒假。
      label: empty
        ? node.type === PredicateType.AND
          ? 'AND ⟨空⟩ → 恒真'
          : 'OR ⟨空⟩ → 恒假'
        : `${node.type.toUpperCase()} · ${children.length} 项`,
      pointer: at,
      field: null,
      fieldKind: null,
      valueType: null,
      clause: mergeClause(children),
      children,
    };
  }

  if (node.type === PredicateType.NOT) {
    const child = predicateNode(node.operand, join(at, 'operand'), model);
    return {
      node: AstNodeKind.NOT,
      label: 'NOT',
      pointer: at,
      field: null,
      fieldKind: null,
      valueType: null,
      clause: child.clause ?? null,
      children: [child],
    };
  }

  const leaf = node as Extract<Predicate, { field: string }>;
  const spec = fieldOf(model, leaf.field);
  const base = {
    pointer: at,
    field: leaf.field,
    fieldKind: spec?.kind ?? null,
    valueType: spec?.type ?? null,
    clause: clauseOfField(leaf.field, model),
    children: [],
  };

  switch (node.type) {
    case PredicateType.IN:
    case PredicateType.NOT_IN:
      return {
        ...base,
        node: AstNodeKind.IN_LIST,
        label:
          `${leaf.field} ${node.type === PredicateType.NOT_IN ? 'NOT IN' : 'IN'} ` +
          `(${node.values.map(describeLiteral).join(', ')})`,
        detail: { negated: node.type === PredicateType.NOT_IN, literals: node.values },
      };

    case PredicateType.BETWEEN:
      return {
        ...base,
        node: AstNodeKind.BETWEEN,
        label:
          `${leaf.field} ∈ ` +
          `${node.lowerInclusive === false ? '(' : '['}${boundText(node.lower)}, ` +
          `${boundText(node.upper)}${node.upperInclusive === true ? ']' : ')'}`,
        detail: {
          lower: node.lower,
          upper: node.upper,
          lowerInclusive: node.lowerInclusive !== false,
          upperInclusive: node.upperInclusive === true,
        },
      };

    case PredicateType.IS_NULL:
    case PredicateType.IS_NOT_NULL:
      return {
        ...base,
        node: AstNodeKind.NULL_CHECK,
        label: `${leaf.field} ${node.type === PredicateType.IS_NULL ? 'IS NULL' : 'IS NOT NULL'}`,
        detail: { op: node.type },
      };

    case PredicateType.LIKE:
    case PredicateType.STARTS_WITH:
    case PredicateType.ENDS_WITH:
      return {
        ...base,
        node: AstNodeKind.TEXT_MATCH,
        label: `${leaf.field} ${node.type} ${JSON.stringify(node.pattern)}`,
        detail: {
          op: node.type,
          pattern: node.pattern,
          escape: node.escape ?? null,
          ignoreCase: node.ignoreCase === true,
        },
      };

    case PredicateType.EQ:
    case PredicateType.NE:
    case PredicateType.GT:
    case PredicateType.GTE:
    case PredicateType.LT:
    case PredicateType.LTE:
      return {
        ...base,
        node: AstNodeKind.COMPARISON,
        label: `${leaf.field} ${SYMBOL[node.type]} ${describeLiteral(node.value)}`,
        detail: { op: node.type, literal: node.value },
      };

    default:
      return {
        ...base,
        node: AstNodeKind.EXTENSION,
        label: `${node.type}(${leaf.field}, …)`,
        detail: { op: node.type, args: (node as { args?: Literal[] }).args ?? [] },
      };
  }
}

const SYMBOL: Record<string, string> = {
  eq: '=',
  ne: '≠',
  gt: '>',
  gte: '≥',
  lt: '<',
  lte: '≤',
};

function boundText(bound: Literal | null): string {
  return bound === null ? '∞' : describeLiteral(bound);
}

function orderByNode(query: Query): AstNode {
  const terms = query.orderBy ?? [];
  return {
    node: AstNodeKind.ORDER_BY,
    label: `${terms.length} 项`,
    pointer: join(ROOT, 'orderBy'),
    clause: null,
    children: terms.map((term, i) => ({
      node: AstNodeKind.ORDER_TERM,
      label:
        `${term.ref} ${(term.direction ?? 'asc').toUpperCase()}` +
        `${term.nulls ? ` NULLS ${term.nulls.toUpperCase()}` : ''}`,
      pointer: join(ROOT, 'orderBy', i),
      clause: null,
      detail: { ...term },
      children: [],
    })),
  };
}

function pageNode(query: Query): AstNode {
  return {
    node: AstNodeKind.PAGE,
    label: `LIMIT ${query.page?.limit ?? '—'}${query.page?.cursor ? ' + cursor' : ''}`,
    pointer: join(ROOT, 'page'),
    clause: null,
    detail: { ...query.page },
    children: [],
  };
}

function contextNode(query: Query): AstNode {
  const ctx = query.context ?? {};
  return {
    node: AstNodeKind.CONTEXT,
    label: `${ctx.tenant ?? '?'} / ${ctx.actor ?? '?'} / ${ctx.purpose ?? '?'}`,
    pointer: join(ROOT, 'context'),
    clause: null,
    detail: { ...ctx },
    children: [],
  };
}

function optionsNode(query: Query): AstNode {
  const options = query.options ?? {};
  const hints = Object.keys(options.hints ?? {});
  return {
    node: AstNodeKind.OPTIONS,
    label: hints.length > 0 ? `${hints.length} 项提示` : '无 hint',
    pointer: join(ROOT, 'options'),
    clause: null,
    detail: { ...options },
    children: [],
  };
}

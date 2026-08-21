/** 查询构建器的状态机。所有更新都是不可变的。 */

import { moveItem, removeAt, replaceAt, withPredicateAt } from '../protocol/mutate';
import { segments } from '../protocol/pointer';
import type {
  DialectName,
  HintValue,
  ModelSpec,
  OrderBy,
  Page,
  Predicate,
  Projection,
  Query,
  QueryOptions,
  RequestContext,
} from '../protocol/types';
import { DialectName as Dialects } from '../protocol/types';

export interface BuilderState {
  model: ModelSpec | null;
  query: Query;
  dialect: DialectName;
  /** 从 AST 或校验面板点过来的焦点，用于反向高亮构建器控件。 */
  focus: string | null;
}

export const EMPTY_QUERY: Query = {
  model: '',
  select: [],
  page: { limit: 100 },
  // context 三个字段必填，所以给一份可用的默认值 —— 但用户清空它就会看见
  // CONTEXT_REQUIRED，这条演示是刻意保留的。
  context: { tenant: 'fliggy', actor: 'user:1', purpose: 'console' },
  options: {},
};

export function initialState(): BuilderState {
  return { model: null, query: EMPTY_QUERY, dialect: Dialects.MYSQL, focus: null };
}

export type Action =
  | { type: 'selectModel'; model: ModelSpec }
  | { type: 'refreshModel'; model: ModelSpec }
  | { type: 'setQuery'; query: Query }
  | { type: 'addProjection'; projection: Projection }
  | { type: 'updateProjection'; index: number; projection: Projection }
  | { type: 'removeProjection'; index: number }
  | { type: 'moveProjection'; from: number; to: number }
  | { type: 'setPredicate'; pointer: string; node: Predicate }
  | { type: 'removePredicate'; pointer: string }
  | { type: 'appendOperand'; pointer: string; node: Predicate }
  | { type: 'setRootPredicate'; node: Predicate | null }
  | { type: 'setMeasureFilter'; index: number; node: Predicate | null }
  | { type: 'addOrderBy'; term: OrderBy }
  | { type: 'updateOrderBy'; index: number; term: OrderBy }
  | { type: 'removeOrderBy'; index: number }
  | { type: 'setPage'; page: Page }
  | { type: 'setContext'; context: RequestContext }
  | { type: 'setOptions'; options: QueryOptions }
  | { type: 'setHint'; name: string; value: HintValue | null }
  | { type: 'setDialect'; dialect: DialectName }
  | { type: 'setFocus'; pointer: string | null };

export function reducer(state: BuilderState, action: Action): BuilderState {
  switch (action.type) {
    case 'selectModel':
      return {
        ...state,
        model: action.model,
        // 换模型就重置查询：字段能力换了一整套，留着旧条件只会造出一堆违规。
        query: { ...EMPTY_QUERY, model: action.model.name },
        focus: null,
      };

    case 'refreshModel':
      // 同一个模型换了引擎画像（切方言）—— 字段能力没变，查询留着。
      return { ...state, model: action.model };

    case 'setQuery':
      return { ...state, query: action.query, focus: null };

    case 'addProjection':
      return withQuery(state, { select: [...state.query.select, action.projection] });

    case 'updateProjection':
      return withQuery(state, {
        select: replaceAt(state.query.select, action.index, action.projection),
      });

    case 'removeProjection':
      return withQuery(state, { select: removeAt(state.query.select, action.index) });

    case 'moveProjection':
      return withQuery(state, {
        select: moveItem(state.query.select, action.from, action.to),
      });

    case 'setPredicate':
      return {
        ...state,
        query: withPredicateAt(state.query, action.pointer, () => action.node),
      };

    case 'removePredicate':
      return {
        ...state,
        query: withPredicateAt(state.query, action.pointer, () => undefined),
        focus: null,
      };

    case 'appendOperand':
      return {
        ...state,
        query: withPredicateAt(state.query, action.pointer, (node) => {
          if (!node || (node.type !== 'and' && node.type !== 'or')) return node;
          return { ...node, operands: [...node.operands, action.node] };
        }),
      };

    case 'setRootPredicate': {
      const query = { ...state.query };
      if (action.node) query.where = action.node;
      else delete query.where;
      return { ...state, query };
    }

    case 'setMeasureFilter':
      return withQuery(state, {
        select: state.query.select.map((p, i) => {
          if (i !== action.index || p.kind !== 'measure') return p;
          const copy = { ...p };
          if (action.node) copy.where = action.node;
          else delete copy.where;
          return copy;
        }),
      });

    case 'addOrderBy':
      return withQuery(state, { orderBy: [...(state.query.orderBy ?? []), action.term] });

    case 'updateOrderBy':
      return withQuery(state, {
        orderBy: replaceAt(state.query.orderBy ?? [], action.index, action.term),
      });

    case 'removeOrderBy':
      return withQuery(state, { orderBy: removeAt(state.query.orderBy ?? [], action.index) });

    case 'setPage':
      return withQuery(state, { page: action.page });

    case 'setContext':
      return withQuery(state, { context: action.context });

    case 'setOptions':
      return withQuery(state, { options: action.options });

    case 'setHint': {
      const hints = { ...(state.query.options?.hints ?? {}) };
      if (action.value === null) delete hints[action.name];
      else hints[action.name] = action.value;
      return withQuery(state, { options: { ...state.query.options, hints } });
    }

    case 'setDialect':
      return { ...state, dialect: action.dialect };

    case 'setFocus':
      return { ...state, focus: action.pointer };
  }
}

function withQuery(state: BuilderState, patch: Partial<Query>): BuilderState {
  return { ...state, query: { ...state.query, ...patch } };
}

/** 从 `/select/{i}` 之类的指针里取出投影下标。 */
export function projectionIndexOf(pointer: string): number | null {
  const segs = segments(pointer);
  if (segs[0] !== 'select') return null;
  const index = Number(segs[1]);
  return Number.isInteger(index) ? index : null;
}

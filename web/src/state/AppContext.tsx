import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useReducer,
  useState,
  type ReactNode,
} from 'react';

import { DataSource, defaultDataSource, resolveApi, type SqpApi } from '../api';
import type { HealthResponse, ValidateResponse, Violation } from '../api/types';
import { findIncomplete, type Incompleteness } from '../protocol/completeness';
import type { ModelSummary } from '../protocol/types';
import { buildIndex, EMPTY_INDEX, type DiagnosticIndex } from './diagnostics';
import { initialState, reducer, type Action, type BuilderState } from './reducer';

interface AppValue {
  state: BuilderState;
  dispatch: (action: Action) => void;
  api: SqpApi | null;
  dataSource: DataSource;
  setDataSource: (source: DataSource) => void;
  models: ModelSummary[];
  health: HealthResponse | null;
  /** 后端连不上时的原因，用于顶栏提示。 */
  connectionError: string | null;
  diagnostics: DiagnosticIndex;
  violations: Violation[];
  warnings: Violation[];
  queryHash: string | null;
  validating: boolean;
  /** 跑过一趟校验、拿到结果了吗。没跑过 ≠ 通过。 */
  validated: boolean;
  /**
   * 表单还没填完的地方（目前只有 between 的未设置边界）。
   * 非空时**不向后端发任何带 query 的请求** —— 明知不合法还发，
   * 不叫「让协议挡住」。
   */
  incomplete: Incompleteness[];
  incompleteAt: (pointer: string) => Incompleteness[];
}

const AppContext = createContext<AppValue | null>(null);

export function AppProvider({ children }: { children: ReactNode }) {
  const [state, dispatch] = useReducer(reducer, undefined, initialState);
  const [dataSource, setDataSource] = useState<DataSource>(defaultDataSource);
  const [api, setApi] = useState<SqpApi | null>(null);
  const [models, setModels] = useState<ModelSummary[]>([]);
  const [health, setHealth] = useState<HealthResponse | null>(null);
  const [connectionError, setConnectionError] = useState<string | null>(null);
  const [result, setResult] = useState<ValidateResponse | null>(null);
  const [validating, setValidating] = useState(false);

  // 数据源变了就整套重来：模型清单、健康状态、已选模型都可能不同。
  useEffect(() => {
    let cancelled = false;
    setApi(null);
    setModels([]);
    setHealth(null);
    setConnectionError(null);

    resolveApi(dataSource)
      .then(async (impl) => {
        if (cancelled) return;
        setApi(impl);
        const [healthResult, modelsResult] = await Promise.allSettled([
          impl.health(),
          impl.models(),
        ]);
        if (cancelled) return;
        if (healthResult.status === 'fulfilled') setHealth(healthResult.value);
        if (modelsResult.status === 'fulfilled') setModels(modelsResult.value.models);
        else setConnectionError(describe(modelsResult.reason));
      })
      .catch((error: unknown) => {
        if (!cancelled) setConnectionError(describe(error));
      });

    return () => {
      cancelled = true;
    };
  }, [dataSource]);

  const { model, query } = state;
  const incomplete = useMemo(() => findIncomplete(query), [query]);

  // 校验随查询变化自动重跑。协议一次返回全部违规，所以不需要「逐条修」的节奏。
  useEffect(() => {
    if (!api || !model || query.select.length === 0 || incomplete.length > 0) {
      setResult(null);
      return;
    }
    let cancelled = false;
    setValidating(true);
    const timer = setTimeout(() => {
      api
        .validate(query)
        .then((response) => {
          if (!cancelled) setResult(response);
        })
        .catch((error: unknown) => {
          if (!cancelled) setConnectionError(describe(error));
        })
        .finally(() => {
          if (!cancelled) setValidating(false);
        });
    }, 250);

    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [api, model, query, incomplete]);

  const violations = useMemo(() => result?.violations ?? [], [result]);
  const warnings = useMemo(() => result?.warnings ?? [], [result]);
  const diagnostics = useMemo(
    () => (result ? buildIndex(query, violations, warnings) : EMPTY_INDEX),
    [result, query, violations, warnings],
  );

  const incompleteAt = useCallback(
    (pointer: string) => incomplete.filter((item) => item.pointer === pointer),
    [incomplete],
  );

  const value = useMemo<AppValue>(
    () => ({
      state,
      dispatch,
      api,
      dataSource,
      setDataSource,
      models,
      health,
      connectionError,
      diagnostics,
      violations,
      warnings,
      queryHash: result?.queryHash ?? null,
      validating,
      validated: result !== null,
      incomplete,
      incompleteAt,
    }),
    [
      state,
      api,
      dataSource,
      models,
      health,
      connectionError,
      diagnostics,
      violations,
      warnings,
      result,
      validating,
      incomplete,
      incompleteAt,
    ],
  );

  return <AppContext.Provider value={value}>{children}</AppContext.Provider>;
}

export function useApp(): AppValue {
  const value = useContext(AppContext);
  if (!value) throw new Error('useApp 必须在 AppProvider 内使用');
  return value;
}

/** 某个控件身上的诊断信息 + 是否被 AST/校验面板点亮。 */
export function useControl(pointer: string) {
  const { diagnostics, state, dispatch, incompleteAt } = useApp();
  const focus = useCallback(
    () => dispatch({ type: 'setFocus', pointer }),
    [dispatch, pointer],
  );
  return {
    violations: diagnostics.violations.get(pointer) ?? [],
    warnings: diagnostics.warnings.get(pointer) ?? [],
    incomplete: incompleteAt(pointer),
    focused: state.focus === pointer,
    focus,
  };
}

function describe(error: unknown): string {
  if (error instanceof Error) return error.message;
  return String(error);
}

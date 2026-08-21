import { useCallback, useEffect, useRef, useState } from 'react';

interface EndpointState<T> {
  data: T | null;
  error: string | null;
  loading: boolean;
}

/**
 * 面板拉数据的通用外壳。
 *
 * `key` 变了就重跑；`factory` 为 null 表示条件不满足（没选模型、没有列），
 * 此时不发请求也不报错 —— 空状态不是错误状态。
 */
export function useEndpoint<T>(factory: (() => Promise<T>) | null, key: string) {
  const [state, setState] = useState<EndpointState<T>>({
    data: null,
    error: null,
    loading: false,
  });
  const [nonce, setNonce] = useState(0);
  const factoryRef = useRef(factory);
  factoryRef.current = factory;

  useEffect(() => {
    const run = factoryRef.current;
    if (!run) {
      setState({ data: null, error: null, loading: false });
      return;
    }
    let cancelled = false;
    setState((prev) => ({ ...prev, loading: true, error: null }));
    run()
      .then((data) => {
        if (!cancelled) setState({ data, error: null, loading: false });
      })
      .catch((error: unknown) => {
        if (!cancelled) {
          setState({
            data: null,
            error: error instanceof Error ? error.message : String(error),
            loading: false,
          });
        }
      });
    return () => {
      cancelled = true;
    };
  }, [key, nonce]);

  const reload = useCallback(() => setNonce((n) => n + 1), []);
  return { ...state, reload };
}

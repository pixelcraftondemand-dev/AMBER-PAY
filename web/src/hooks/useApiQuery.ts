import { useCallback, useEffect, useState } from 'react';
import { ApiError } from '../api/client';
import { request } from '../api/requests';
import { useOnline } from './useOnline';

export type QueryState<T> =
  | { kind: 'loading' }
  | { kind: 'error'; message: string }
  | { kind: 'ready'; data: T };

/**
 * Standard data-fetch state machine (docs/ux-flows.md §2: loading, error,
 * retry; offline gates the fetch). Used by every list/detail screen so the
 * §53 screen states behave identically everywhere.
 */
export function useApiQuery<T>(path: string | null): {
  state: QueryState<T>;
  reload: () => void;
} {
  const online = useOnline();
  const [state, setState] = useState<QueryState<T>>({ kind: 'loading' });
  const [tick, setTick] = useState(0);

  const reload = useCallback(() => setTick((t) => t + 1), []);

  useEffect(() => {
    if (!online || path === null) return;
    let cancelled = false;
    setState({ kind: 'loading' });
    (async () => {
      try {
        const data = await request<T>(path);
        if (!cancelled) setState({ kind: 'ready', data });
      } catch (err) {
        if (!cancelled) {
          setState({
            kind: 'error',
            message:
              err instanceof ApiError ? err.message : 'Something went wrong. Please try again.',
          });
        }
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [path, online, tick]);

  return { state, reload };
}

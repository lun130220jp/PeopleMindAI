import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '../api/client';

export interface ApiState<T> {
  data: T | undefined;
  loading: boolean;
  error: unknown;
  reload: () => void;
}

/** GET a resource; `path === null` skips the call. Stale responses (path changed meanwhile) are discarded. */
export function useApi<T>(path: string | null, pollMs?: number): ApiState<T> {
  const [data, setData] = useState<T | undefined>(undefined);
  const [loading, setLoading] = useState<boolean>(path !== null);
  const [error, setError] = useState<unknown>(null);
  const [tick, setTick] = useState(0);
  const first = useRef(true);

  useEffect(() => {
    first.current = true;
  }, [path]);

  useEffect(() => {
    if (path === null) return undefined;
    const ctrl = new AbortController();
    if (first.current) setLoading(true);
    api<T>(path, { signal: ctrl.signal })
      .then((d) => {
        setData(d);
        setError(null);
      })
      .catch((e: unknown) => {
        if (!ctrl.signal.aborted) setError(e);
      })
      .finally(() => {
        if (!ctrl.signal.aborted) {
          first.current = false;
          setLoading(false);
        }
      });
    return () => ctrl.abort();
  }, [path, tick]);

  useEffect(() => {
    if (!pollMs || path === null) return undefined;
    const t = setInterval(() => setTick((n) => n + 1), pollMs);
    return () => clearInterval(t);
  }, [pollMs, path]);

  const reload = useCallback(() => setTick((n) => n + 1), []);
  return { data, loading, error, reload };
}

import { Button, Empty, Result, Skeleton, Typography } from 'antd';
import type { ReactNode } from 'react';
import { ApiError } from '../api/client';

export function LoadingState({ label = 'Loading…' }: { label?: string }) {
  return (
    <div role="status" aria-label={label} data-testid="state-loading">
      <Skeleton active paragraph={{ rows: 3 }} />
    </div>
  );
}

export function EmptyState({ description, action }: { description: string; action?: ReactNode }) {
  return (
    <div data-testid="state-empty">
      <Empty description={description}>{action}</Empty>
    </div>
  );
}

export function PermissionDenied({ message }: { message?: string }) {
  return (
    <div data-testid="state-forbidden">
      <Result
        status="403"
        title="Permission denied"
        subTitle={message ?? 'Your role does not allow access to this page or resource.'}
      />
    </div>
  );
}

export function errorText(error: unknown): string {
  if (error instanceof ApiError) return error.message;
  if (error instanceof Error) return error.message;
  return 'Unexpected error';
}

export function ErrorState({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const api = error instanceof ApiError ? error : null;
  return (
    <div data-testid="state-error">
      <Result
        status="error"
        title={api?.errorCode ?? 'Something went wrong'}
        subTitle={
          <>
            <div>{errorText(error)}</div>
            {api?.traceId && (
              <Typography.Text type="secondary" copyable={{ text: api.traceId }}>
                Trace ID: {api.traceId}
              </Typography.Text>
            )}
          </>
        }
        extra={onRetry ? <Button onClick={onRetry}>Retry</Button> : undefined}
      />
    </div>
  );
}

/**
 * Renders exactly one of the four UI states (Loading, Empty, Error, Permission Denied) or the content.
 */
export function AsyncView<T>({
  state,
  isEmpty,
  emptyText,
  emptyAction,
  children,
}: {
  state: { data: T | undefined; loading: boolean; error: unknown; reload?: () => void };
  isEmpty?: (d: T) => boolean;
  emptyText?: string;
  emptyAction?: ReactNode;
  children: (data: T) => ReactNode;
}) {
  if (state.loading && state.data === undefined) return <LoadingState />;
  if (state.error) {
    if (state.error instanceof ApiError && state.error.forbidden) return <PermissionDenied />;
    if (state.data === undefined) return <ErrorState error={state.error} onRetry={state.reload} />;
  }
  if (state.data === undefined) return <LoadingState />;
  if (isEmpty?.(state.data)) return <EmptyState description={emptyText ?? 'Nothing here yet'} action={emptyAction} />;
  return <>{children(state.data)}</>;
}

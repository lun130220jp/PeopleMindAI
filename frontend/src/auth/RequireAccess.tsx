import type { ReactNode } from 'react';
import { PermissionDenied } from '../components/StateViews';
import { canAccess, type RouteKey } from './access';
import { useAuth } from './AuthContext';

/** Route guard: a direct URL to a page the role cannot use shows Permission Denied (no data is requested). */
export function RequireAccess({ route, children }: { route: RouteKey; children: ReactNode }) {
  const { identity } = useAuth();
  if (!canAccess(identity, route)) return <PermissionDenied />;
  return <>{children}</>;
}

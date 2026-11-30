import type { Identity, RoleCode } from '../api/types';

/**
 * Route access rules (UI hint only; the backend re-checks every request). Mirrors RolePermissions.java.
 */
export type RouteKey =
  | 'dashboard'
  | 'chat'
  | 'knowledge'
  | 'hr'
  | 'reports'
  | 'approvals'
  | 'agent-jobs'
  | 'notifications'
  | 'admin';

const RULES: Record<RouteKey, (id: Identity) => boolean> = {
  dashboard: () => true,
  chat: (id) => id.permissions.includes('chat:use'),
  knowledge: (id) => id.permissions.includes('knowledge:read'),
  hr: (id) => id.permissions.includes('leave:read:own') && id.employeeId !== null,
  reports: (id) =>
    ['report:generate:department', 'report:generate:tenant', 'report:approve'].some((p) => id.permissions.includes(p)),
  approvals: (id) => id.permissions.includes('approval:decide:assigned'),
  'agent-jobs': () => true,
  notifications: () => true,
  admin: (id) => id.roles.includes('ADMIN'),
};

export function canAccess(identity: Identity | null, route: RouteKey): boolean {
  return identity !== null && RULES[route](identity);
}

export function hasPermission(identity: Identity | null, permission: string): boolean {
  return identity?.permissions.includes(permission) ?? false;
}

const ROLE_LABELS: Record<RoleCode, string> = {
  ADMIN: 'Administrator',
  HR_MANAGER: 'HR Manager',
  HR: 'HR Officer',
  MANAGER: 'Manager',
  EMPLOYEE: 'Employee',
  REPORT_SCHEDULER: 'Report Scheduler',
};

const ROLE_ORDER: RoleCode[] = ['ADMIN', 'HR_MANAGER', 'HR', 'MANAGER', 'EMPLOYEE', 'REPORT_SCHEDULER'];

/** Highest role for the top bar ("Apex · HR Manager"). */
export function primaryRoleLabel(roles: RoleCode[]): string {
  const top = ROLE_ORDER.find((r) => roles.includes(r));
  return top ? ROLE_LABELS[top] : 'User';
}

export function roleLabel(role: RoleCode): string {
  return ROLE_LABELS[role] ?? role;
}

export function tenantLabel(code: string): string {
  return code ? code.charAt(0).toUpperCase() + code.slice(1) : '';
}

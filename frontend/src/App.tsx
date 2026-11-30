import { App as AntApp, ConfigProvider } from 'antd';
import enUS from 'antd/locale/en_US';
import { lazy, Suspense, type ReactNode } from 'react';
import { BrowserRouter, Navigate, Route, Routes } from 'react-router-dom';
import type { Identity } from './api/types';
import type { RouteKey } from './auth/access';
import { AuthProvider, useAuth } from './auth/AuthContext';
import { RequireAccess } from './auth/RequireAccess';
import AppLayout from './layout/AppLayout';
import { LoadingState } from './components/StateViews';
import DashboardPage from './pages/DashboardPage';
import LoginPage from './pages/LoginPage';

// pages are code-split; the chart library only loads with the Reports page
const AgentJobsPage = lazy(() => import('./pages/AgentJobsPage'));
const ApprovalsPage = lazy(() => import('./pages/ApprovalsPage'));
const HrPage = lazy(() => import('./pages/HrPage'));
const NotificationsPage = lazy(() => import('./pages/NotificationsPage'));
const AdminPage = lazy(() => import('./pages/admin/AdminPage'));
const ChatPage = lazy(() => import('./pages/chat/ChatPage'));
const KnowledgePage = lazy(() => import('./pages/knowledge/KnowledgePage'));
const ReportsPage = lazy(() => import('./pages/reports/ReportsPage'));

const PAGES: { path: string; route: RouteKey; element: ReactNode }[] = [
  { path: '/chat', route: 'chat', element: <ChatPage /> },
  { path: '/knowledge', route: 'knowledge', element: <KnowledgePage /> },
  { path: '/hr', route: 'hr', element: <HrPage /> },
  { path: '/reports', route: 'reports', element: <ReportsPage /> },
  { path: '/approvals', route: 'approvals', element: <ApprovalsPage /> },
  { path: '/agent-jobs', route: 'agent-jobs', element: <AgentJobsPage /> },
  { path: '/notifications', route: 'notifications', element: <NotificationsPage /> },
  { path: '/admin', route: 'admin', element: <AdminPage /> },
];

export function AppRoutes() {
  const { identity } = useAuth();
  // no token in memory = not signed in, whatever the URL (a reload always lands here: no persisted token)
  if (!identity) return <LoginPage />;
  return (
    <Routes>
      <Route element={<AppLayout />}>
        <Route index element={<DashboardPage />} />
        {PAGES.map((p) => (
          <Route
            key={p.path}
            path={p.path}
            element={
              <RequireAccess route={p.route}>
                <Suspense fallback={<LoadingState />}>{p.element}</Suspense>
              </RequireAccess>
            }
          />
        ))}
        <Route path="*" element={<Navigate to="/" replace />} />
      </Route>
    </Routes>
  );
}

export function Providers({ children, identity }: { children: ReactNode; identity?: Identity | null }) {
  return (
    <ConfigProvider locale={enUS}>
      <AntApp>
        <AuthProvider initialIdentity={identity ?? null}>{children}</AuthProvider>
      </AntApp>
    </ConfigProvider>
  );
}

export default function App() {
  return (
    <Providers>
      <BrowserRouter>
        <AppRoutes />
      </BrowserRouter>
    </Providers>
  );
}

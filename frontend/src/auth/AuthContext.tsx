import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { api, onUnauthorized, setAccessToken } from '../api/client';
import type { Identity, LoginResponse } from '../api/types';

interface AuthState {
  identity: Identity | null;
  /** Set when the session ended because the server rejected the token (expired / revoked). */
  sessionExpired: boolean;
  login: (tenantCode: string, username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
}

const AuthContext = createContext<AuthState | null>(null);

export function AuthProvider({ children, initialIdentity = null }: { children: ReactNode; initialIdentity?: Identity | null }) {
  const [identity, setIdentity] = useState<Identity | null>(initialIdentity);
  const [sessionExpired, setSessionExpired] = useState(false);

  useEffect(() => {
    onUnauthorized(() => {
      setIdentity((current) => {
        if (current) setSessionExpired(true);
        return null;
      });
    });
    return () => onUnauthorized(null);
  }, []);

  const login = useCallback(async (tenantCode: string, username: string, password: string) => {
    const res = await api<LoginResponse>('/api/v1/auth/login', {
      method: 'POST',
      body: { tenantCode, username, password },
      anonymous: true,
    });
    setAccessToken(res.accessToken); // memory only
    setSessionExpired(false);
    setIdentity(res.user);
  }, []);

  const logout = useCallback(async () => {
    try {
      await api<void>('/api/v1/auth/logout', { method: 'POST' });
    } catch {
      // the token is dropped locally either way
    }
    setAccessToken(null);
    setIdentity(null);
  }, []);

  const value = useMemo(() => ({ identity, sessionExpired, login, logout }), [identity, sessionExpired, login, logout]);
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth outside AuthProvider');
  return ctx;
}

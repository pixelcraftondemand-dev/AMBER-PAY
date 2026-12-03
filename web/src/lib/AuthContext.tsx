import {
  createContext,
  type PropsWithChildren,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
} from 'react';
import { apiRequest, ApiError } from '../api/client';
import {
  clearSession,
  getRefreshToken,
  setSession,
  type StoredSession,
} from './auth-session';

interface AuthContextValue {
  authenticated: boolean;
  loading: boolean;
  signIn: (session: StoredSession) => void;
  signOut: () => Promise<void>;
}

interface RefreshPair {
  access_token: string;
  refresh_token: string;
  expires_in: number;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: PropsWithChildren) {
  const [authenticated, setAuthenticated] = useState(false);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    const refreshToken = getRefreshToken();
    if (!refreshToken) {
      setLoading(false);
      return;
    }

    void apiRequest<RefreshPair>('/auth/refresh', {
      method: 'POST',
      body: { refresh_token: refreshToken },
      token: null,
    })
      .then((pair) => {
        setSession({
          accessToken: pair.access_token,
          refreshToken: pair.refresh_token,
          expiresIn: pair.expires_in,
        });
        setAuthenticated(true);
      })
      .catch(() => clearSession())
      .finally(() => setLoading(false));
  }, []);

  const signIn = useCallback((session: StoredSession) => {
    setSession(session);
    setAuthenticated(true);
  }, []);

  const signOut = useCallback(async () => {
    const refreshToken = getRefreshToken();
    try {
      if (refreshToken) {
        await apiRequest('/auth/logout', {
          method: 'POST',
          body: { refresh_token: refreshToken },
          token: null,
        });
      }
    } catch (error) {
      if (!(error instanceof ApiError)) throw error;
    } finally {
      clearSession();
      setAuthenticated(false);
    }
  }, []);

  const value = useMemo(
    () => ({ authenticated, loading, signIn, signOut }),
    [authenticated, loading, signIn, signOut],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const value = useContext(AuthContext);
  if (!value) throw new Error('useAuth must be used inside AuthProvider');
  return value;
}

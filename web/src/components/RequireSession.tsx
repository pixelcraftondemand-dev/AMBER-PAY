import { Outlet, useLocation, useNavigate } from 'react-router-dom';
import { useSession } from '../lib/session';
import { Login } from '../screens/Login';

/**
 * Session gate (docs/ux-flows.md §2): 401-expiry returns the user to login
 * with a safe message and preserves the intended destination. Used as a
 * layout route — the child route renders through <Outlet /> after the check.
 */
export function RequireSession() {
  const session = useSession();
  const location = useLocation();
  const navigate = useNavigate();

  if (session.kind === 'loading') return null;

  if (session.kind === 'signedOut' || session.kind === 'expired') {
    return (
      <Login
        expired={session.kind === 'expired'}
        nextPath={(location.state as { next?: string } | null)?.next ?? '/home'}
        onSignedIn={() => navigate(location.pathname, { replace: true })}
      />
    );
  }
  return <Outlet />;
}

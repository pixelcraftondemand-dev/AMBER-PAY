import { Navigate, Route, Routes, useLocation } from 'react-router-dom';
import { Layout } from './components/Layout';
import { Home } from './screens/Home';
import { Activity } from './screens/Activity';
import { SendMoney } from './screens/SendMoney';
import { Topup } from './screens/Topup';
import { Withdraw } from './screens/Withdraw';
import { Receive } from './screens/Receive';
import { Beneficiaries } from './screens/Beneficiaries';
import { Security } from './screens/Security';
import { Devices, Sessions } from './screens/DevicesSessions';
import { ApiKeys } from './screens/ApiKeys';
import { TransactionDetail } from './screens/TransactionDetail';
import { WalletDetail } from './screens/WalletDetail';
import { Wallets } from './screens/Wallets';
import { Login } from './screens/Login';
import { Register } from './screens/Register';
import { ForgotPassword } from './screens/ForgotPassword';
import { Kyc } from './screens/Kyc';
import { Disputes, DisputeDetail } from './screens/Disputes';
import { CheckoutScreen } from './screens/Checkout';
import { PayLink } from './screens/PayLink';
import { Merchant } from './screens/Merchant';
import { Business } from './screens/Business';
import { Admin } from './screens/Admin';
import { Support } from './screens/Support';
import { RequireSession } from './components/RequireSession';
import { useSession } from './lib/session';

/** Landing: signed-out users see login, signed-in go to wallets. */
function Landing() {
  const session = useSession();
  const location = useLocation();
  if (session.kind === 'signedIn') return <Navigate to="/wallets" replace />;
  return (
    <Navigate
      to="/login"
      replace
      state={{ next: location.state ? (location.state as { next?: string }).next : '/home' }}
    />
  );
}

/**
 * Route map (docs/ux-flows.md §1). Public surfaces (auth, buyer checkout,
 * payment links) render directly; everything else sits behind the session
 * gate. There is no longer an unauthenticated app view: balances and
 * transfers always require a session, and session expiry lands on login with
 * the destination preserved (docs/ux-flows.md §2).
 */
export function App() {
  return (
    <Routes>
      {/* Public: buyer-facing + auth */}
      <Route element={<Layout />}>
        <Route path="/" element={<Landing />} />
        <Route path="/login" element={<Login />} />
        <Route path="/register" element={<Register />} />
        <Route path="/forgot-password" element={<ForgotPassword />} />
        <Route path="/checkout/:id" element={<CheckoutScreen />} />
        <Route path="/pay/:linkId" element={<PayLink />} />

        {/* Session-gated app */}
        <Route element={<RequireSession />}>
          <Route path="/home" element={<Home />} />
          <Route path="/wallets" element={<Wallets />} />
          <Route path="/wallets/:id" element={<WalletDetail />} />
          <Route path="/activity" element={<Activity />} />
          <Route path="/send" element={<SendMoney />} />
          <Route path="/topup" element={<Topup />} />
          <Route path="/withdraw" element={<Withdraw />} />
          <Route path="/receive" element={<Receive />} />
          <Route path="/beneficiaries" element={<Beneficiaries />} />
          <Route path="/kyc" element={<Kyc />} />
          <Route path="/transactions" element={<Navigate to="/activity" replace />} />
          <Route path="/transactions/:id" element={<TransactionDetail />} />
          <Route path="/disputes" element={<Disputes />} />
          <Route path="/disputes/:id" element={<DisputeDetail />} />
          <Route path="/settings" element={<Navigate to="/security" replace />} />
          <Route path="/security" element={<Security />} />
          <Route path="/settings/security" element={<Navigate to="/security" replace />} />
          <Route path="/settings/security/devices" element={<Devices />} />
          <Route path="/settings/security/sessions" element={<Sessions />} />
          <Route path="/settings/api-keys" element={<ApiKeys />} />
          <Route path="/merchant" element={<Merchant />} />
          <Route path="/business" element={<Business />} />
          <Route path="/admin" element={<Admin />} />
          <Route path="/support" element={<Support />} />
        </Route>
      </Route>

      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  );
}

import { AppLayout, AuthGate, type NavItem } from '@myiot/ui';
import { Navigate, Route, Routes } from 'react-router-dom';
import { BridgePage } from './pages/Bridge';
import { ClientsPage } from './pages/Clients';
import { DashboardPage } from './pages/Dashboard';
import { EdgesPage } from './pages/Edges';
import { RetainAclPage } from './pages/RetainAcl';
import { TracePage } from './pages/Trace';

const NAV: NavItem[] = [
  { to: '/', label: '대시보드', code: 'S1' },
  { to: '/edges', label: '엣지', code: 'S2' },
  { to: '/clients', label: '클라이언트·구독', code: 'S3' },
  { to: '/bridge', label: '브리지', code: 'S4' },
  { to: '/trace', label: '메시지 추적', code: 'S5' },
  { to: '/retain-acl', label: 'retain · ACL', code: 'S6' },
];

export function App() {
  return (
    <AuthGate title="사이트 콘솔 (L3.5 DMZ)">
      <AppLayout title="사이트 콘솔" zone="L3.5 산업용 DMZ" nav={NAV}>
        <Routes>
          <Route path="/" element={<DashboardPage />} />
          <Route path="/edges" element={<EdgesPage />} />
          <Route path="/edges/:edge" element={<EdgesPage />} />
          <Route path="/clients" element={<ClientsPage />} />
          <Route path="/bridge" element={<BridgePage />} />
          <Route path="/trace" element={<TracePage />} />
          <Route path="/retain-acl" element={<RetainAclPage />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </AppLayout>
    </AuthGate>
  );
}

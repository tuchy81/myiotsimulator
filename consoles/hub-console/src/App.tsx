import { AppLayout, type NavItem } from '@myiot/ui';
import { Navigate, Route, Routes } from 'react-router-dom';
import { AssetsPage } from './pages/Assets';
import { CommandsPage } from './pages/Commands';
import { DashboardPage } from './pages/Dashboard';
import { DataPage } from './pages/Data';
import { DlqPage } from './pages/Dlq';
import { GroupsPage } from './pages/Groups';
import { MessagesPage } from './pages/Messages';
import { EdgeDetailPage, RegistryPage, SiteDetailPage } from './pages/Registry';
import { StatePage } from './pages/State';
import { TopicsPage } from './pages/Topics';
import { SiteSelect } from './site';

const NAV: NavItem[] = [
  { to: '/', label: '대시보드', code: 'H1' },
  { to: '/topics', label: 'Kafka 토픽', code: 'H2' },
  { to: '/messages', label: '메시지 브라우저', code: 'H3' },
  { to: '/groups', label: '컨슈머 그룹', code: 'H4' },
  { to: '/registry', label: '사이트·엣지', code: 'H5' },
  { to: '/assets', label: '자산 매핑', code: 'H6' },
  { to: '/state', label: '장치 상태', code: 'H7' },
  { to: '/data', label: '데이터 탐색', code: 'H8' },
  { to: '/commands', label: '명령', code: 'H9' },
  { to: '/dlq', label: 'DLQ', code: 'H10' },
];

export function App() {
  return (
    <AppLayout title="허브 콘솔" zone="L4 사업부 IT망" nav={NAV} headerRight={<SiteSelect />}>
      <Routes>
        <Route path="/" element={<DashboardPage />} />
        <Route path="/topics" element={<TopicsPage />} />
        <Route path="/messages" element={<MessagesPage />} />
        <Route path="/groups" element={<GroupsPage />} />
        <Route path="/registry" element={<RegistryPage />} />
        <Route path="/registry/sites/:code" element={<SiteDetailPage />} />
        <Route path="/registry/edges/:id" element={<EdgeDetailPage />} />
        <Route path="/assets" element={<AssetsPage />} />
        <Route path="/state" element={<StatePage />} />
        <Route path="/data" element={<DataPage />} />
        <Route path="/commands" element={<CommandsPage />} />
        <Route path="/dlq" element={<DlqPage />} />
        <Route path="*" element={<Navigate to="/" />} />
      </Routes>
    </AppLayout>
  );
}

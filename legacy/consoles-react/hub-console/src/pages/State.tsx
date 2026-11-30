import { Badge, Drawer, Group, Paper, SegmentedControl, Table, Text, Title } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, fmtAgo, fmtTs, JsonView, PageHeader, StatusBadge } from '@myiot/ui';
import { useState } from 'react';
import { siteQs, useSite } from '../site';
import type { DeviceState } from '../types';

export function StatePage() {
  const { site } = useSite();
  const [filter, setFilter] = useState('ALL');
  const [sel, setSel] = useState<DeviceState | null>(null);
  const q = useQuery({ queryKey: ['state', site], queryFn: () => api.get<DeviceState[]>(`/api/state?${siteQs(site)}`), refetchInterval: 5_000 });
  const rows = (q.data ?? []).filter((s) => filter === 'ALL' || s.state === filter || (filter === 'BUFFERING' && s.buffering));
  const devicesOf = (e: DeviceState) => (q.data ?? []).filter((d) => d.kind === 'DEVICE' && d.site === e.site && d.edgeNodeId === e.edgeNodeId);

  return (
    <>
      <PageHeader title="장치 상태" code="H7">
        <SegmentedControl size="xs" value={filter} onChange={setFilter} data={['ALL', 'ONLINE', 'OFFLINE', 'STALE', 'BUFFERING']} />
      </PageHeader>
      <Paper withBorder radius="md">
        <Table striped highlightOnHover fz="sm">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>종류</Table.Th>
              <Table.Th>사이트</Table.Th>
              <Table.Th>엣지</Table.Th>
              <Table.Th>장치</Table.Th>
              <Table.Th>상태</Table.Th>
              <Table.Th>사유</Table.Th>
              <Table.Th>bdSeq</Table.Th>
              <Table.Th>마지막 수신</Table.Th>
              <Table.Th>상태 변경</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {rows.map((s) => (
              <Table.Tr key={`${s.site}/${s.edgeNodeId}/${s.deviceId ?? ''}`} style={{ cursor: 'pointer' }} onClick={() => setSel(s.kind === 'EDGE' ? s : (q.data ?? []).find((e) => e.kind === 'EDGE' && e.edgeNodeId === s.edgeNodeId) ?? s)}>
                <Table.Td><Badge variant="outline" size="sm">{s.kind}</Badge></Table.Td>
                <Table.Td>{s.site}</Table.Td>
                <Table.Td>{s.edgeNodeId}</Table.Td>
                <Table.Td>{s.deviceId ?? ''}</Table.Td>
                <Table.Td>
                  <Group gap={4}>
                    <StatusBadge status={s.state} />
                    {s.buffering && <StatusBadge status="BUFFERING" />}
                  </Group>
                </Table.Td>
                <Table.Td>{s.reason}</Table.Td>
                <Table.Td>{s.bdSeq ?? ''}</Table.Td>
                <Table.Td>{fmtAgo(s.lastSeen)}</Table.Td>
                <Table.Td>{fmtTs(s.since)}</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
        {rows.length === 0 && <Text c="dimmed" p="md" size="sm">상태 정보 없음 (엣지 BIRTH 대기)</Text>}
      </Paper>
      <Drawer opened={!!sel} onClose={() => setSel(null)} position="right" size="lg" title={sel ? `${sel.site} / ${sel.edgeNodeId}` : ''}>
        {sel && (
          <>
            <Group mb="sm">
              <StatusBadge status={sel.state} />
              {sel.buffering && <StatusBadge status="BUFFERING" />}
              <Text size="sm">{sel.reason} · {fmtTs(sel.since)} 부터</Text>
            </Group>
            <Title order={6} mb={4}>health (_sys/*)</Title>
            <JsonView value={sel.health ?? {}} />
            <Title order={6} mt="md" mb={4}>장치</Title>
            <Table fz="xs">
              <Table.Tbody>
                {devicesOf(sel).map((d) => (
                  <Table.Tr key={d.deviceId}>
                    <Table.Td>{d.deviceId}</Table.Td>
                    <Table.Td><StatusBadge status={d.state} /></Table.Td>
                    <Table.Td>{d.reason}</Table.Td>
                    <Table.Td>{fmtTs(d.since)}</Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </>
        )}
      </Drawer>
    </>
  );
}

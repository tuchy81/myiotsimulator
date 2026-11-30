import { Badge, Drawer, Paper, Table, Text } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, PageHeader, StatusBadge } from '@myiot/ui';
import { useState } from 'react';
import type { GroupInfo } from '../types';

const LAG_THRESHOLD = 10_000;

export function GroupsPage() {
  const [sel, setSel] = useState<string | null>(null);
  const q = useQuery({ queryKey: ['groups'], queryFn: () => api.get<GroupInfo[]>('/api/admin/kafka/groups'), refetchInterval: 10_000 });
  const d = useQuery({
    queryKey: ['group', sel],
    enabled: !!sel,
    queryFn: () => api.get<GroupInfo>(`/api/admin/kafka/groups/${encodeURIComponent(sel!)}`),
    refetchInterval: 5_000,
  });
  const groups = (q.data ?? []).filter((g) => !g.groupId.startsWith('console-consumer-'));

  return (
    <>
      <PageHeader title="컨슈머 그룹" code="H4" />
      <Paper withBorder radius="md">
        <Table striped highlightOnHover fz="sm">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>그룹</Table.Th>
              <Table.Th>상태</Table.Th>
              <Table.Th>멤버</Table.Th>
              <Table.Th>토픽</Table.Th>
              <Table.Th>총 lag</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {groups.map((g) => (
              <Table.Tr key={g.groupId} style={{ cursor: 'pointer' }} onClick={() => setSel(g.groupId)}>
                <Table.Td><Text ff="monospace" size="sm">{g.groupId}</Text></Table.Td>
                <Table.Td><StatusBadge status={g.state === 'Stable' ? 'ONLINE' : g.state === 'Empty' ? 'OFFLINE' : 'STALE'} label={g.state} /></Table.Td>
                <Table.Td>{g.members}</Table.Td>
                <Table.Td><Text size="xs">{g.topics.join(', ')}</Text></Table.Td>
                <Table.Td>
                  {g.totalLag > LAG_THRESHOLD ? <Badge color="red">{g.totalLag.toLocaleString()}</Badge> : g.totalLag.toLocaleString()}
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </Paper>
      <Drawer opened={!!sel} onClose={() => setSel(null)} position="right" size="xl" title={`그룹 ${sel ?? ''}`}>
        {d.data && (
          <>
            <Text size="sm" mb="xs">
              상태 {d.data.state} · 멤버 {d.data.memberList.map((m) => `${m.clientId}(${m.partitions})`).join(', ') || '없음'}
            </Text>
            <Table fz="xs" striped withTableBorder>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>토픽</Table.Th>
                  <Table.Th>P</Table.Th>
                  <Table.Th>커밋</Table.Th>
                  <Table.Th>끝</Table.Th>
                  <Table.Th>lag</Table.Th>
                  <Table.Th>소유</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(d.data.partitions ?? []).map((p) => (
                  <Table.Tr key={`${p.topic}-${p.partition}`} bg={p.lag > LAG_THRESHOLD ? 'var(--mantine-color-red-0)' : undefined}>
                    <Table.Td>{p.topic}</Table.Td>
                    <Table.Td>{p.partition}</Table.Td>
                    <Table.Td>{p.committed}</Table.Td>
                    <Table.Td>{p.endOffset}</Table.Td>
                    <Table.Td>{p.lag}</Table.Td>
                    <Table.Td>{p.owner ?? '-'}</Table.Td>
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

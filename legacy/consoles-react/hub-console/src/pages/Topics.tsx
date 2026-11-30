import { Badge, Button, Group, Paper, Table, Text } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, fmtBytes, PageHeader, useHasRole } from '@myiot/ui';
import { useNavigate } from 'react-router-dom';
import { useSite } from '../site';
import type { TopicInfo, TopicResult } from '../types';
import { notifyError, notifyOk } from '../util';

function fmtRetention(ms: number | null, policy: string | null) {
  if (policy === 'compact') return 'compacted';
  if (!ms || ms < 0) return '-';
  const d = ms / 86_400_000;
  return d >= 1 ? `${Math.round(d)}일` : `${Math.round(ms / 3_600_000)}시간`;
}

export function TopicsPage() {
  const { site, sites } = useSite();
  const nav = useNavigate();
  const admin = useHasRole('ADMIN');
  const q = useQuery({
    queryKey: ['topics'],
    queryFn: () => api.get<{ topics: TopicInfo[]; missing: string[] }>('/api/admin/kafka/topics'),
    refetchInterval: 15_000,
  });
  const provision = async (s: string) => {
    try {
      const r = await api.post<TopicResult[]>(`/api/admin/kafka/topics/provision?site=${encodeURIComponent(s)}`);
      notifyOk(r.map((x) => `${x.topic}: ${x.status}`).join(', '));
      q.refetch();
    } catch (e) {
      notifyError(e);
    }
  };
  const topics = (q.data?.topics ?? []).filter((t) => !site || !/^iiot\.(raw|std|dlq|cmd\.request)\./.test(t.name) || t.name.endsWith(`.${site}`));

  return (
    <>
      <PageHeader title="Kafka 토픽" code="H2">
        {admin &&
          sites
            .filter((s) => !site || s.site_code === site)
            .map((s) => (
              <Button key={s.site_code} size="xs" variant="light" onClick={() => provision(s.site_code)}>
                {s.site_code} 토픽 프로비저닝
              </Button>
            ))}
      </PageHeader>
      {(q.data?.missing ?? []).length > 0 && (
        <Paper withBorder p="sm" mb="md" bg="var(--mantine-color-orange-0)">
          <Text size="sm" fw={600}>표준 토픽 누락</Text>
          <Group gap={6} mt={4}>
            {q.data!.missing.map((m) => (
              <Badge key={m} color="orange" variant="light">{m}</Badge>
            ))}
          </Group>
        </Paper>
      )}
      <Paper withBorder radius="md">
        <Table striped highlightOnHover fz="sm">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>이름</Table.Th>
              <Table.Th>파티션</Table.Th>
              <Table.Th>RF</Table.Th>
              <Table.Th>보존</Table.Th>
              <Table.Th>메시지</Table.Th>
              <Table.Th>크기</Table.Th>
              <Table.Th>최근 1분 유입</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {topics.map((t) => (
              <Table.Tr key={t.name} style={{ cursor: 'pointer' }} onClick={() => nav(`/messages?topic=${encodeURIComponent(t.name)}`)}>
                <Table.Td><Text ff="monospace" size="sm">{t.name}</Text></Table.Td>
                <Table.Td>{t.partitions}</Table.Td>
                <Table.Td>{t.replicationFactor}</Table.Td>
                <Table.Td>{fmtRetention(t.retentionMs, t.cleanupPolicy)}</Table.Td>
                <Table.Td>{t.messages.toLocaleString()}</Table.Td>
                <Table.Td>{fmtBytes(t.sizeBytes)}</Table.Td>
                <Table.Td>{t.ratePerMin === null ? '-' : `${t.ratePerMin} msg/분`}</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </Paper>
    </>
  );
}

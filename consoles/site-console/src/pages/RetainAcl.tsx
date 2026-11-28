import { Badge, Grid, Stack, Table, Text } from '@mantine/core';
import { api, ConfirmButton, fmtTs, JsonView, PageHeader, useHasRole } from '@myiot/ui';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { notifyErr, notifyOk, Section } from '../common';
import { isoToMs } from '../types';

interface Retained {
  topic: string;
  qos: number;
  from: string | null;
  publishAt: string | null;
  payload: unknown;
  size?: number;
}

interface AclInfo {
  path: string;
  content: string;
  rules: { index: number; permission: string; rule: string; comment: string | null }[];
  denies: { ts: number; clientid: string; username: string; topic: string; action: string; source: string; peerhost: string }[];
  denyTotal: number | null;
  denyEventsInstalled: boolean;
}

export function RetainAclPage() {
  const isAdmin = useHasRole('ADMIN');
  const qc = useQueryClient();
  const retained = useQuery({ queryKey: ['retained'], queryFn: () => api.get<Retained[]>('/api/site/retained') });
  const acl = useQuery({ queryKey: ['acl'], queryFn: () => api.get<AclInfo>('/api/site/acl'), refetchInterval: 5000 });

  return (
    <Stack>
      <PageHeader title="retain · ACL" code="S6" />
      <Section title={`retain 메시지 ${retained.data?.length ?? 0}건`}>
        <Table striped fz="sm">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>토픽</Table.Th>
              <Table.Th>발행자</Table.Th>
              <Table.Th>시각</Table.Th>
              <Table.Th>페이로드</Table.Th>
              <Table.Th />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {(retained.data ?? []).map((r) => (
              <Table.Tr key={r.topic}>
                <Table.Td><code>{r.topic}</code></Table.Td>
                <Table.Td>{r.from ?? '-'}</Table.Td>
                <Table.Td>{fmtTs(isoToMs(r.publishAt))}</Table.Td>
                <Table.Td maw={420}><JsonView value={r.payload} maxHeight={120} /></Table.Td>
                <Table.Td>
                  <ConfirmButton
                    size="compact-xs"
                    variant="light"
                    color="red"
                    disabled={!isAdmin}
                    confirmTitle="retain 삭제"
                    confirmText={`${r.topic}의 retain 메시지를 삭제합니다. STATE를 지우면 엣지가 Primary Host를 offline으로 판단할 수 있습니다.`}
                    onConfirm={async () => {
                      try {
                        await api.del(`/api/site/retained?topic=${encodeURIComponent(r.topic)}`);
                        notifyOk('삭제했습니다');
                        qc.invalidateQueries({ queryKey: ['retained'] });
                      } catch (e) {
                        notifyErr(e);
                      }
                    }}
                  >
                    삭제
                  </ConfirmButton>
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </Section>
      <Grid>
        <Grid.Col span={{ base: 12, xl: 7 }}>
          <Section title="ACL 규칙 (읽기 전용)" right={<Text size="xs" c="dimmed">{acl.data?.path} · 순서대로 평가, 첫 매칭, 기본 거부</Text>}>
            <Table fz="xs" striped>
              <Table.Thead>
                <Table.Tr><Table.Th>#</Table.Th><Table.Th>권한</Table.Th><Table.Th>규칙</Table.Th></Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(acl.data?.rules ?? []).map((r) => (
                  <Table.Tr key={r.index}>
                    <Table.Td>{r.index}</Table.Td>
                    <Table.Td><Badge size="xs" color={r.permission === 'allow' ? 'green' : 'red'} variant="light">{r.permission}</Badge></Table.Td>
                    <Table.Td>
                      {r.comment && <Text size="xs" c="dimmed">{r.comment}</Text>}
                      <code style={{ wordBreak: 'break-all' }}>{r.rule}</code>
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Section>
        </Grid.Col>
        <Grid.Col span={{ base: 12, xl: 5 }}>
          <Section
            title="최근 ACL 거부"
            right={<Badge color="red" variant="light">누적 {acl.data?.denyTotal ?? '-'}</Badge>}
          >
            {acl.data && !acl.data.denyEventsInstalled && <Text size="xs" c="orange">EMQX 거부 이벤트 규칙을 아직 설치하지 못했습니다</Text>}
            <Table fz="xs" striped>
              <Table.Thead>
                <Table.Tr><Table.Th>시각</Table.Th><Table.Th>주체</Table.Th><Table.Th>동작</Table.Th><Table.Th>토픽</Table.Th></Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(acl.data?.denies ?? []).map((d, i) => (
                  <Table.Tr key={i}>
                    <Table.Td>{fmtTs(d.ts)}</Table.Td>
                    <Table.Td>{d.username}<Text size="xs" c="dimmed">{d.peerhost}</Text></Table.Td>
                    <Table.Td>{d.action}</Table.Td>
                    <Table.Td style={{ wordBreak: 'break-all' }}><code>{d.topic}</code></Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Section>
        </Grid.Col>
      </Grid>
    </Stack>
  );
}

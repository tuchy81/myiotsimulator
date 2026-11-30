import { Group, SegmentedControl, SimpleGrid, Stack, Table, Text } from '@mantine/core';
import { api, ConfirmButton, fmtTs, PageHeader, StatusBadge, useHasRole } from '@myiot/ui';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { notifyErr, notifyOk, Section } from '../common';
import { isoToMs, type ClientRow, type Subscription } from '../types';

const TYPE_LABEL: Record<string, string> = { edge: '엣지', bridge: '브리지', admin: '모니터', other: '기타' };

export function ClientsPage() {
  const [type, setType] = useState('');
  const [selected, setSelected] = useState<string | null>(null);
  const canOperate = useHasRole('OPERATOR');
  const qc = useQueryClient();
  const clients = useQuery({ queryKey: ['clients', type], queryFn: () => api.get<ClientRow[]>(`/api/site/clients${type ? `?type=${type}` : ''}`) });
  const subs = useQuery({
    queryKey: ['subscriptions', selected],
    queryFn: () => api.get<Subscription[]>(`/api/site/subscriptions${selected ? `?clientId=${encodeURIComponent(selected)}` : ''}`),
  });

  return (
    <Stack>
      <PageHeader title="클라이언트·구독" code="S3">
        <SegmentedControl
          size="xs"
          value={type}
          onChange={setType}
          data={[
            { label: '전체', value: '' },
            { label: '엣지', value: 'edge' },
            { label: '브리지', value: 'bridge' },
            { label: '모니터', value: 'admin' },
            { label: '기타', value: 'other' },
          ]}
        />
      </PageHeader>
      <Section title={`MQTT 클라이언트 ${clients.data?.length ?? 0}개`}>
        <Table.ScrollContainer minWidth={1000}>
          <Table striped highlightOnHover fz="sm">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>clientId (= 인증서 CN)</Table.Th>
                <Table.Th>유형</Table.Th>
                <Table.Th>상태</Table.Th>
                <Table.Th>IP</Table.Th>
                <Table.Th>접속/해제 시각</Table.Th>
                <Table.Th>keepalive</Table.Th>
                <Table.Th>세션 만료</Table.Th>
                <Table.Th>구독</Table.Th>
                <Table.Th>inflight</Table.Th>
                <Table.Th>큐</Table.Th>
                <Table.Th>수신/송신</Table.Th>
                <Table.Th />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {(clients.data ?? []).map((c) => (
                <Table.Tr
                  key={c.clientid}
                  onClick={() => setSelected(selected === c.clientid ? null : c.clientid)}
                  bg={selected === c.clientid ? 'var(--mantine-color-blue-0)' : undefined}
                  style={{ cursor: 'pointer' }}
                >
                  <Table.Td fw={600}>{c.clientid}</Table.Td>
                  <Table.Td>{TYPE_LABEL[c.type] ?? c.type}</Table.Td>
                  <Table.Td><StatusBadge status={c.connected ? 'CONNECTED' : 'DISCONNECTED'} /></Table.Td>
                  <Table.Td>{c.ip ?? '-'}</Table.Td>
                  <Table.Td>{fmtTs(isoToMs(c.connected ? c.connectedAt : c.disconnectedAt ?? c.connectedAt))}</Table.Td>
                  <Table.Td>{c.keepalive}s</Table.Td>
                  <Table.Td>{c.expiryInterval}s</Table.Td>
                  <Table.Td>{c.subscriptions}</Table.Td>
                  <Table.Td>{c.inflight}</Table.Td>
                  <Table.Td>{c.mqueueLen}{c.mqueueDropped ? ` (드롭 ${c.mqueueDropped})` : ''}</Table.Td>
                  <Table.Td>{c.recvMsg} / {c.sendMsg}</Table.Td>
                  <Table.Td onClick={(e) => e.stopPropagation()}>
                    {c.connected && (
                      <ConfirmButton
                        size="compact-xs"
                        variant="light"
                        color="red"
                        disabled={!canOperate}
                        confirmTitle="강제 종료"
                        confirmText={`${c.clientid}의 연결을 강제로 끊습니다.`}
                        onConfirm={async () => {
                          try {
                            await api.del(`/api/site/clients/${encodeURIComponent(c.clientid)}`);
                            notifyOk(`${c.clientid} 강제 종료`);
                            qc.invalidateQueries({ queryKey: ['clients'] });
                          } catch (e) {
                            notifyErr(e);
                          }
                        }}
                      >
                        강제 종료
                      </ConfirmButton>
                    )}
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Table.ScrollContainer>
      </Section>
      <SimpleGrid cols={1}>
        <Section title={selected ? `구독 — ${selected}` : '구독 (전체)'} right={selected && <Text size="xs" c="dimmed">행을 다시 누르면 전체 보기</Text>}>
          <Table striped fz="sm">
            <Table.Thead>
              <Table.Tr><Table.Th>클라이언트</Table.Th><Table.Th>토픽 필터</Table.Th><Table.Th>QoS</Table.Th></Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {(subs.data ?? []).map((s) => (
                <Table.Tr key={`${s.clientid}-${s.topic}`}>
                  <Table.Td>
                    <Group gap={6}>{s.clientid}<Text size="xs" c="dimmed">{TYPE_LABEL[s.type]}</Text></Group>
                  </Table.Td>
                  <Table.Td><code>{s.topic}</code></Table.Td>
                  <Table.Td>{s.qos}</Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Section>
      </SimpleGrid>
    </Stack>
  );
}

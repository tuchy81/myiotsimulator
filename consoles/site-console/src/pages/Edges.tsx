import { Badge, Button, Drawer, Group, SimpleGrid, Stack, Table, Text, TextInput } from '@mantine/core';
import { api, ConfirmButton, fmtAgo, fmtTs, PageHeader, StatusBadge, useHasRole } from '@myiot/ui';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { EventTable, notifyErr, notifyOk, Section } from '../common';
import { isoToMs, type ClientRow, type EdgeRow, type EdgeSessionInfo, type SiteEvent, type Subscription } from '../types';

interface EdgeDetail {
  edgeNodeId: string;
  client: ClientRow | null;
  subscriptionList: Subscription[];
  session:
    | (EdgeSessionInfo & {
        devices: { deviceId: string; online: boolean; lastSeen: number; birthTs: number | null }[];
        events: { id: number; ts: number; type: string; edgeNodeId: string; message: string }[];
      })
    | null;
  bridgeError?: string;
}

function sparkplugStatus(s: EdgeSessionInfo | null) {
  if (!s) return <Text c="dimmed" size="xs">세션 없음</Text>;
  if (s.online && s.birthReceived) return <StatusBadge status="ONLINE" />;
  if (s.online) return <StatusBadge status="STALE" label="BIRTH 대기" />;
  return <StatusBadge status="OFFLINE" />;
}

export function EdgesPage() {
  const { edge } = useParams();
  const nav = useNavigate();
  const [filter, setFilter] = useState('');
  const q = useQuery({
    queryKey: ['edges'],
    queryFn: () => api.get<{ bridgeReachable: boolean; bridgeError?: string; edges: EdgeRow[] }>('/api/site/edges'),
    refetchInterval: 5000,
  });
  const rows = (q.data?.edges ?? []).filter((r) => r.edgeNodeId.includes(filter.toUpperCase()));

  return (
    <Stack>
      <PageHeader title="엣지" code="S2">
        <TextInput placeholder="엣지 ID 검색" value={filter} onChange={(e) => setFilter(e.currentTarget.value)} size="xs" />
      </PageHeader>
      {q.data && !q.data.bridgeReachable && (
        <Text c="orange" size="sm">브리지 응답 없음 — 브로커 접속 정보만 표시합니다 ({q.data.bridgeError})</Text>
      )}
      <Section title={`엣지 ${rows.length}대`}>
        <Table.ScrollContainer minWidth={1100}>
          <Table striped highlightOnHover fz="sm">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>엣지</Table.Th>
                <Table.Th>MQTT</Table.Th>
                <Table.Th>Sparkplug</Table.Th>
                <Table.Th>인증서 CN</Table.Th>
                <Table.Th>IP</Table.Th>
                <Table.Th>접속 시각</Table.Th>
                <Table.Th>bdSeq</Table.Th>
                <Table.Th>lastSeq</Table.Th>
                <Table.Th>장치</Table.Th>
                <Table.Th>gap</Table.Th>
                <Table.Th>rebirth</Table.Th>
                <Table.Th>msg/s</Table.Th>
                <Table.Th>마지막 수신</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {rows.map((r) => (
                <Table.Tr key={r.edgeNodeId} style={{ cursor: 'pointer' }} onClick={() => nav(`/edges/${r.edgeNodeId}`)}>
                  <Table.Td fw={600}>{r.edgeNodeId}</Table.Td>
                  <Table.Td><StatusBadge status={r.connected ? 'CONNECTED' : 'DISCONNECTED'} /></Table.Td>
                  <Table.Td>{sparkplugStatus(r.session)}</Table.Td>
                  <Table.Td>{r.certCn ?? '-'}</Table.Td>
                  <Table.Td>{r.ip ?? '-'}</Table.Td>
                  <Table.Td>{fmtTs(isoToMs(r.connectedAt))}</Table.Td>
                  <Table.Td>{r.session?.bdSeq ?? '-'}</Table.Td>
                  <Table.Td>{r.session?.lastSeq ?? '-'}</Table.Td>
                  <Table.Td>{r.session?.deviceCount ?? '-'}</Table.Td>
                  <Table.Td c={r.session?.gapCount ? 'orange' : undefined}>{r.session?.gapCount ?? '-'}</Table.Td>
                  <Table.Td>{r.session?.rebirthCount ?? '-'}</Table.Td>
                  <Table.Td>{r.session?.msgPerSec ?? '-'}</Table.Td>
                  <Table.Td>{fmtAgo(r.session?.lastMsgTs)}</Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Table.ScrollContainer>
      </Section>
      <Drawer opened={!!edge} onClose={() => nav('/edges')} position="right" size="xl" title={`엣지 ${edge ?? ''}`}>
        {edge && <EdgeDetailView edge={edge} />}
      </Drawer>
    </Stack>
  );
}

function EdgeDetailView({ edge }: { edge: string }) {
  const qc = useQueryClient();
  const canOperate = useHasRole('OPERATOR');
  const q = useQuery({ queryKey: ['edge', edge], queryFn: () => api.get<EdgeDetail>(`/api/site/edges/${edge}`), refetchInterval: 5000 });
  const d = q.data;
  if (!d) return null;
  const s = d.session;
  const rebirth = async () => {
    try {
      await api.post(`/api/site/edges/${edge}/rebirth`);
      notifyOk('Rebirth 요청을 보냈습니다');
      qc.invalidateQueries({ queryKey: ['edge', edge] });
    } catch (e) {
      notifyErr(e);
    }
  };
  const events: SiteEvent[] = (s?.events ?? []).map((e) => ({ ...e, source: 'bridge' }));

  return (
    <Stack>
      <Group>
        <Button size="xs" disabled={!canOperate} onClick={rebirth}>
          수동 Rebirth
        </Button>
        <ConfirmButton
          size="xs"
          variant="light"
          color="red"
          disabled={!canOperate || !d.client?.connected}
          confirmTitle="강제 종료"
          confirmText={`${edge}의 MQTT 연결을 강제로 끊습니다. 엣지는 자동 재접속합니다.`}
          onConfirm={async () => {
            try {
              await api.del(`/api/site/clients/${edge}`);
              notifyOk('강제 종료했습니다');
              qc.invalidateQueries();
            } catch (e) {
              notifyErr(e);
            }
          }}
        >
          강제 종료
        </ConfirmButton>
      </Group>
      <SimpleGrid cols={2}>
        <Section title="MQTT 연결">
          {d.client ? (
            <Stack gap={4}>
              <Text size="sm">상태 <StatusBadge status={d.client.connected ? 'CONNECTED' : 'DISCONNECTED'} /></Text>
              <Text size="sm">CN {d.client.certCn} · {d.client.ip}:{d.client.port}</Text>
              <Text size="sm">접속 {fmtTs(isoToMs(d.client.connectedAt))}</Text>
              <Text size="sm">keepalive {d.client.keepalive}s · MQTT v{d.client.protoVer} · inflight {d.client.inflight}</Text>
              <Text size="sm">수신 {d.client.recvMsg} · 송신 {d.client.sendMsg}</Text>
            </Stack>
          ) : (
            <Text c="dimmed" size="sm">브로커에 세션 없음</Text>
          )}
        </Section>
        <Section title="Sparkplug 세션 (브리지)">
          {s ? (
            <Stack gap={4}>
              <Text size="sm">상태 {sparkplugStatus(s)}</Text>
              <Text size="sm">bdSeq {s.bdSeq ?? '-'} · lastSeq {s.lastSeq ?? '-'}</Text>
              <Text size="sm">NBIRTH {fmtTs(s.birthTs)}</Text>
              <Text size="sm">gap {s.gapCount} · rebirth {s.rebirthCount} (마지막 {fmtAgo(s.lastRebirthTs)})</Text>
              <Text size="sm">msg/s {s.msgPerSec} · 누적 {s.msgTotal}</Text>
            </Stack>
          ) : (
            <Text c="dimmed" size="sm">{d.bridgeError ? `브리지 응답 없음: ${d.bridgeError}` : '브리지가 아직 이 엣지의 메시지를 받지 않았습니다'}</Text>
          )}
        </Section>
      </SimpleGrid>
      <Section title="구독">
        <Table fz="xs">
          <Table.Tbody>
            {d.subscriptionList.map((x) => (
              <Table.Tr key={x.topic}>
                <Table.Td><code>{x.topic}</code></Table.Td>
                <Table.Td>QoS {x.qos}</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </Section>
      <Section title="장치">
        <Table fz="xs">
          <Table.Thead>
            <Table.Tr><Table.Th>장치</Table.Th><Table.Th>상태</Table.Th><Table.Th>DBIRTH</Table.Th><Table.Th>마지막 수신</Table.Th></Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {(s?.devices ?? []).map((x) => (
              <Table.Tr key={x.deviceId}>
                <Table.Td>{x.deviceId}</Table.Td>
                <Table.Td><StatusBadge status={x.online ? 'ONLINE' : 'OFFLINE'} /></Table.Td>
                <Table.Td>{fmtTs(x.birthTs)}</Table.Td>
                <Table.Td>{fmtAgo(x.lastSeen)}</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </Section>
      <Section title="최근 이벤트" right={<Badge variant="light">{events.length}</Badge>}>
        <EventTable events={events} compact />
      </Section>
    </Stack>
  );
}

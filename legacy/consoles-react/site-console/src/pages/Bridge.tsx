import { Group, SimpleGrid, Stack, Table, Text } from '@mantine/core';
import { api, ConfirmButton, fmtAgo, fmtTs, PageHeader, StatCard, useHasRole } from '@myiot/ui';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { EventTable, notifyErr, notifyOk, Section } from '../common';
import type { BridgeStatus, SiteEvent } from '../types';

interface RouteStat {
  key: string;
  input: string;
  output: string;
  total: number;
  lastMinute: number;
  failed: number;
}

interface DownlinkStats {
  running: boolean;
  consumerGroup: string;
  topic: string;
  lag: number | null;
  published: number;
  errors: number;
  lastPublishedTs: number | null;
  lastError: string | null;
}

const SEQ_TYPES = new Set(['SEQ_GAP', 'REBIRTH', 'NBIRTH', 'NDEATH', 'NDEATH_STALE']);

export function BridgePage() {
  const isAdmin = useHasRole('ADMIN');
  const qc = useQueryClient();
  const status = useQuery({ queryKey: ['bridge', 'status'], queryFn: () => api.get<BridgeStatus>('/api/site/bridge/status'), refetchInterval: 5000 });
  const routes = useQuery({ queryKey: ['bridge', 'routes'], queryFn: () => api.get<RouteStat[]>('/api/site/bridge/routes'), refetchInterval: 5000 });
  const down = useQuery({ queryKey: ['bridge', 'downlink'], queryFn: () => api.get<DownlinkStats>('/api/site/bridge/downlink'), refetchInterval: 5000 });
  const ev = useQuery({
    queryKey: ['bridge', 'events'],
    queryFn: () => api.get<Omit<SiteEvent, 'source'>[]>('/api/site/bridge/events?limit=300'),
    refetchInterval: 5000,
  });
  const s = status.data;
  const seqEvents: SiteEvent[] = (ev.data ?? []).filter((e) => SEQ_TYPES.has(e.type)).map((e) => ({ ...e, source: 'bridge' }));
  const otherEvents: SiteEvent[] = (ev.data ?? []).filter((e) => !SEQ_TYPES.has(e.type)).map((e) => ({ ...e, source: 'bridge' }));

  return (
    <Stack>
      <PageHeader title="브리지 (C07)" code="S4">
        <ConfirmButton
          size="xs"
          variant="light"
          color="blue"
          disabled={!isAdmin || !s?.mqttConnected}
          confirmTitle="STATE 재발행"
          confirmText="spBv1.0/STATE/bridge-{G}에 online을 retain으로 다시 발행합니다(운영자 복구용)."
          onConfirm={async () => {
            try {
              await api.post('/api/site/bridge/state/republish');
              notifyOk('STATE online 재발행');
              qc.invalidateQueries({ queryKey: ['bridge'] });
            } catch (e) {
              notifyErr(e);
            }
          }}
        >
          STATE 재발행
        </ConfirmButton>
      </PageHeader>
      {s && !s.reachable && <Text c="red">브리지 응답 없음: {s.error}</Text>}
      {s?.reachable && (
        <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }}>
          <StatCard label="단계 / 리더" value={s.phase} sub={`${s.hostId} · ${s.leader ? 'leader' : 'standby'} · 기동 ${fmtAgo(s.startedAt)}`} />
          <StatCard label="MQTT" value={s.mqttConnected ? '연결됨' : '끊김'} color={s.mqttConnected ? 'green' : 'red'} sub={`${s.mqttUrl} · ${fmtAgo(s.mqttConnectedAt)}`} />
          <StatCard
            label="Kafka"
            value={s.kafkaHealthy ? '정상' : '오류'}
            color={s.kafkaHealthy ? 'green' : 'red'}
            sub={s.kafkaHealthy ? s.kafkaBootstrap : s.kafkaLastError}
          />
          <StatCard
            label="STATE / 내부 큐"
            value={`${s.state?.online ? 'online' : 'offline'} · ${s.internalQueue?.size}/${s.internalQueue?.max}`}
            color={s.state?.online && !s.internalQueue?.backpressure ? 'green' : 'red'}
            sub={`timestamp ${fmtTs(s.state?.timestamp)} · 버림 ${s.internalQueue?.dropped}`}
          />
        </SimpleGrid>
      )}
      <Section title="라우팅 규칙">
        <Table.ScrollContainer minWidth={800}>
          <Table striped fz="sm">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>규칙</Table.Th>
                <Table.Th>입력</Table.Th>
                <Table.Th>출력</Table.Th>
                <Table.Th ta="right">누적</Table.Th>
                <Table.Th ta="right">최근 1분</Table.Th>
                <Table.Th ta="right">실패</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {(routes.data ?? []).map((r) => (
                <Table.Tr key={r.key}>
                  <Table.Td fw={600}>{r.key}</Table.Td>
                  <Table.Td><code>{r.input}</code></Table.Td>
                  <Table.Td><code>{r.output}</code></Table.Td>
                  <Table.Td ta="right">{r.total}</Table.Td>
                  <Table.Td ta="right">{r.lastMinute}</Table.Td>
                  <Table.Td ta="right" c={r.failed ? 'red' : undefined}>{r.failed}</Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Table.ScrollContainer>
      </Section>
      <Section title="하향 컨슈머 (명령)">
        {down.data ? (
          <Group gap="xl">
            <Text size="sm">그룹 <code>{down.data.consumerGroup}</code></Text>
            <Text size="sm">토픽 <code>{down.data.topic}</code></Text>
            <Text size="sm">lag <b>{down.data.lag ?? '-'}</b></Text>
            <Text size="sm">발행 {down.data.published}</Text>
            <Text size="sm" c={down.data.errors ? 'red' : undefined}>오류 {down.data.errors}</Text>
            <Text size="sm">마지막 발행 {fmtAgo(down.data.lastPublishedTs)}</Text>
            {down.data.lastError && <Text size="xs" c="red">{down.data.lastError}</Text>}
          </Group>
        ) : (
          <Text c="dimmed" size="sm">-</Text>
        )}
      </Section>
      <Section title="seq gap · rebirth 로그">
        <EventTable events={seqEvents.slice(0, 100)} compact />
      </Section>
      <Section title="기타 브리지 이벤트">
        <EventTable events={otherEvents.slice(0, 50)} compact />
      </Section>
    </Stack>
  );
}

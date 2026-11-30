import { Badge, Group, SimpleGrid, Stack, Text } from '@mantine/core';
import { api, fmtAgo, fmtTs, PageHeader, StatCard } from '@myiot/ui';
import { useQuery } from '@tanstack/react-query';
import ReactECharts from 'echarts-for-react';
import { EventTable, OnOff, Section, useLiveEvents } from '../common';
import { fmtUptime, type Overview } from '../types';

export function DashboardPage() {
  const q = useQuery({ queryKey: ['overview'], queryFn: () => api.get<Overview>('/api/site/overview'), refetchInterval: 5000 });
  const live = useLiveEvents(q.data?.events, 15);
  const o = q.data;
  if (!o) return <PageHeader title="대시보드" code="S1" />;
  const b = o.broker;
  const br = o.bridge;
  const ph = o.primaryHost;
  const series = [...o.series].sort((x, y) => x.ts - y.ts);

  return (
    <Stack>
      <PageHeader title={`대시보드 · ${o.site}`} code="S1" />
      <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }}>
        <StatCard
          label="브로커 (C06)"
          value={b.reachable ? b.node?.status ?? 'running' : '응답 없음'}
          color={b.reachable ? 'green' : 'red'}
          sub={b.reachable ? `EMQX ${b.node?.version ?? ''} · 가동 ${fmtUptime(b.node?.uptime)}` : b.error}
        />
        <StatCard
          label="접속 수"
          value={b.connectionsTotal ?? '-'}
          sub={`엣지 ${b.connections?.edge ?? 0} · 브리지 ${b.connections?.bridge ?? 0} · 모니터 ${b.connections?.admin ?? 0} · 기타 ${b.connections?.other ?? 0}`}
        />
        <StatCard
          label="메시지 in / out (msg/s)"
          value={`${b.msgInRate ?? '-'} / ${b.msgOutRate ?? '-'}`}
          sub={`드롭 ${b.droppedRate ?? 0}/s · 누적 드롭 ${b.totals?.['messages.dropped'] ?? 0} · ACL 거부 ${b.totals?.['authorization.deny'] ?? 0}`}
        />
        <StatCard
          label="Primary Host STATE"
          value={ph ? (ph.online ? 'online' : 'offline') : '수신 없음'}
          color={ph?.online ? 'green' : 'red'}
          sub={ph ? `timestamp ${fmtTs(ph.timestamp)} · 수신 ${fmtAgo(ph.receivedAt)}` : o.monitorConnected ? 'retain 메시지 없음' : '모니터 미접속'}
        />
      </SimpleGrid>

      <SimpleGrid cols={{ base: 1, lg: 3 }}>
        <Section title="메시지 처리량 (최근 1시간)">
          <ReactECharts
            style={{ height: 240 }}
            option={{
              tooltip: { trigger: 'axis' },
              legend: { data: ['in', 'out', 'dropped'] },
              grid: { left: 40, right: 10, top: 30, bottom: 30 },
              xAxis: { type: 'time' },
              yAxis: { type: 'value', name: 'msg/s' },
              series: [
                { name: 'in', type: 'line', showSymbol: false, data: series.map((p) => [p.ts, p.inRate]) },
                { name: 'out', type: 'line', showSymbol: false, data: series.map((p) => [p.ts, p.outRate]) },
                { name: 'dropped', type: 'line', showSymbol: false, data: series.map((p) => [p.ts, p.droppedRate]) },
              ],
            }}
          />
        </Section>
        <Section title="브리지 (C07)" right={<OnOff on={br.reachable} onLabel="응답" offLabel="응답 없음" />}>
          {br.reachable ? (
            <Stack gap={6}>
              <Group gap="xs">
                <Text size="sm" w={110}>단계</Text>
                <Badge variant="light">{br.phase}</Badge>
                {br.leader && <Badge variant="light" color="grape">leader</Badge>}
              </Group>
              <Group gap="xs">
                <Text size="sm" w={110}>MQTT</Text>
                <OnOff on={br.mqttConnected} />
              </Group>
              <Group gap="xs">
                <Text size="sm" w={110}>Kafka</Text>
                <OnOff on={br.kafkaHealthy} onLabel="정상" offLabel="오류" />
                {br.kafkaLastError && !br.kafkaHealthy && <Text size="xs" c="red">{br.kafkaLastError}</Text>}
              </Group>
              <Group gap="xs">
                <Text size="sm" w={110}>STATE 발행</Text>
                <OnOff on={br.state?.online} onLabel="online" offLabel="offline" />
                <Text size="xs" c="dimmed">{fmtAgo(br.state?.publishedAt)}</Text>
              </Group>
              <Group gap="xs">
                <Text size="sm" w={110}>내부 큐</Text>
                <Text size="sm" c={br.internalQueue?.backpressure ? 'red' : undefined}>
                  {br.internalQueue?.size} / {br.internalQueue?.max}
                  {br.internalQueue?.backpressure ? ' (포화 → STATE offline)' : ''}
                </Text>
              </Group>
              <Group gap="xs">
                <Text size="sm" w={110}>Kafka 발행</Text>
                <Text size="sm">{br.internalQueue?.sentRecords} 건 · 버림 {br.internalQueue?.dropped}</Text>
              </Group>
            </Stack>
          ) : (
            <Text c="red" size="sm">
              {br.error}
            </Text>
          )}
        </Section>
        <Section title="브로커 상세">
          <Stack gap={6}>
            <Text size="sm">노드 {b.node?.name ?? '-'}</Text>
            <Text size="sm">구독 {b.subscriptions ?? '-'} · retain {b.retained ?? '-'}</Text>
            <Text size="sm">메모리 {b.node?.memoryUsed ?? '-'} / {b.node?.memoryTotal ?? '-'}</Text>
            <Text size="sm">
              누적 수신 {b.totals?.['messages.received'] ?? '-'} · 송신 {b.totals?.['messages.sent'] ?? '-'}
            </Text>
            <Group gap="xs">
              <Text size="sm">모니터 클라이언트</Text>
              <OnOff on={o.monitorConnected} />
            </Group>
          </Stack>
        </Section>
      </SimpleGrid>

      <Section title="최근 이벤트" right={<OnOff on={live.connected} onLabel="실시간" offLabel="재연결 중" />}>
        <EventTable events={live.events} />
      </Section>
    </Stack>
  );
}

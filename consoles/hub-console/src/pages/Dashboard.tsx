import { Badge, Grid, Paper, SimpleGrid, Table, Text, Title } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, fmtTs, PageHeader, StatCard } from '@myiot/ui';
import ReactECharts from 'echarts-for-react';
import { useNavigate } from 'react-router-dom';
import { siteQs, useSite } from '../site';
import type { Overview } from '../types';

const LEVEL_COLOR: Record<string, string> = { error: 'red', warning: 'orange', info: 'blue' };

export function DashboardPage() {
  const { site } = useSite();
  const nav = useNavigate();
  const q = useQuery({
    queryKey: ['overview', site],
    queryFn: () => api.get<Overview>(`/api/admin/overview?${siteQs(site)}`),
    refetchInterval: 10_000,
  });
  const o = q.data;
  const pct = (v: number) => `${(v * 100).toFixed(1)}%`;

  const option = {
    tooltip: { trigger: 'axis' },
    legend: { top: 0 },
    grid: { left: 48, right: 16, top: 32, bottom: 28 },
    xAxis: { type: 'time' },
    yAxis: { type: 'value', name: '건/분' },
    series: (o?.sites ?? []).flatMap((s) => [
      { name: `${s.site} std`, type: 'line', showSymbol: false, data: s.stdSeries.map((p) => [p.ts, p.count]) },
      { name: `${s.site} dlq`, type: 'line', showSymbol: false, lineStyle: { type: 'dashed' }, data: s.dlqSeries.map((p) => [p.ts, p.count]) },
    ]),
  };

  return (
    <>
      <PageHeader title="대시보드" code="H1" />
      {q.error && <Text c="red">{String(q.error)}</Text>}
      <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }} mb="md">
        <div onClick={() => nav('/topics')} style={{ cursor: 'pointer' }}>
          <StatCard
            label="Kafka"
            value={o ? (o.kafka.ok ? `브로커 ${o.kafka.brokers?.length ?? 0}대` : '연결 실패') : '-'}
            color={o && !o.kafka.ok ? 'red' : undefined}
            sub={o?.kafka.ok ? `파티션 ${o.kafka.partitions} · URP ${o.kafka.underReplicatedPartitions}` : o?.kafka.error}
          />
        </div>
        <div onClick={() => nav('/state')} style={{ cursor: 'pointer' }}>
          <StatCard
            label="엣지 ONLINE / OFFLINE / 버퍼링"
            value={o ? `${o.edges.online} / ${o.edges.offline} / ${o.edges.buffering}` : '-'}
            color={o && o.edges.offline > 0 ? 'red' : undefined}
            sub={o ? `장치 ONLINE ${o.edges.devicesOnline} · STALE ${o.edges.devicesStale} · OFFLINE ${o.edges.devicesOffline}` : undefined}
          />
        </div>
        <div onClick={() => nav('/dlq')} style={{ cursor: 'pointer' }}>
          <StatCard label="DLQ 비율 (최근 1시간)" value={o ? pct(o.dlqRatio) : '-'} color={o && o.dlqRatio > 0.05 ? 'orange' : undefined} />
        </div>
        <div onClick={() => nav('/commands')} style={{ cursor: 'pointer' }}>
          <StatCard
            label="명령 성공률 (24시간)"
            value={o ? (o.commands.total ? pct(o.commands.successRate) : '-') : '-'}
            sub={o ? `전체 ${o.commands.total}건 · ${Object.entries(o.commands.byStatus).map(([k, v]) => `${k} ${v}`).join(', ')}` : undefined}
          />
        </div>
      </SimpleGrid>
      <Grid>
        <Grid.Col span={{ base: 12, lg: 8 }}>
          <Paper withBorder p="md" radius="md">
            <Title order={5} mb="xs">사이트별 수집량 (최근 1시간)</Title>
            <Table fz="sm" mb="sm">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>사이트</Table.Th>
                  <Table.Th>raw/분</Table.Th>
                  <Table.Th>std/분</Table.Th>
                  <Table.Th>dlq/분</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(o?.sites ?? []).map((s) => (
                  <Table.Tr key={s.site}>
                    <Table.Td>{s.site}</Table.Td>
                    <Table.Td>{s.rawPerMin}</Table.Td>
                    <Table.Td>{s.stdPerMin}</Table.Td>
                    <Table.Td>{s.dlqPerMin}</Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
            <ReactECharts option={option} style={{ height: 260 }} notMerge />
          </Paper>
        </Grid.Col>
        <Grid.Col span={{ base: 12, lg: 4 }}>
          <Paper withBorder p="md" radius="md">
            <Title order={5} mb="xs">최근 경보</Title>
            {(o?.alerts ?? []).length === 0 && <Text c="dimmed" size="sm">경보 없음</Text>}
            {(o?.alerts ?? []).map((a, i) => (
              <Text key={i} size="sm" mb={6}>
                <Badge size="xs" color={LEVEL_COLOR[a.level] ?? 'gray'} mr={6}>{a.level}</Badge>
                <Text span c="dimmed" size="xs">{fmtTs(a.ts)} · {a.source}</Text>
                <br />
                {a.message}
              </Text>
            ))}
          </Paper>
        </Grid.Col>
      </Grid>
    </>
  );
}

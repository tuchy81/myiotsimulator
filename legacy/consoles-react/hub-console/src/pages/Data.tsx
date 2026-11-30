import { Grid, Paper, Switch, Table, Text, Title } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, fmtAgo, fmtTs, PageHeader, StatusBadge } from '@myiot/ui';
import ReactECharts from 'echarts-for-react';
import { useState } from 'react';
import { siteQs, useSite } from '../site';
import type { Asset, StdRecord } from '../types';
import { fmtValue } from '../util';

export function DataPage() {
  const { site } = useSite();
  const [live, setLive] = useState(true);
  const [sel, setSel] = useState<{ assetId: string; metricId: string } | null>(null);
  const assets = useQuery({ queryKey: ['assets', site], queryFn: () => api.get<Asset[]>(`/api/assets?${siteQs(site)}`) });
  const latest = useQuery({
    queryKey: ['std-latest', site],
    queryFn: () => api.get<StdRecord[]>(`/api/admin/std/latest?${siteQs(site)}`),
    refetchInterval: live ? 3_000 : false,
  });
  const hist = useQuery({
    queryKey: ['std-history', sel],
    enabled: !!sel,
    queryFn: () => api.get<StdRecord[]>(`/api/admin/std/history?assetId=${sel!.assetId}&metricId=${sel!.metricId}`),
    refetchInterval: live ? 3_000 : false,
  });
  const name = (id: string) => assets.data?.find((a) => a.asset_id === id)?.display_name ?? '';
  const pts = (hist.data ?? []).filter((r) => typeof r.value === 'number');
  const option = {
    tooltip: { trigger: 'axis' },
    legend: { top: 0 },
    grid: { left: 56, right: 16, top: 32, bottom: 28 },
    xAxis: { type: 'time' },
    yAxis: { type: 'value', scale: true, name: hist.data?.[0]?.unit ?? '' },
    series: [
      { name: '실시간', type: 'line', showSymbol: false, data: pts.filter((r) => !r.is_historical).map((r) => [r.ts_ms, r.value]) },
      { name: 'is_historical', type: 'scatter', symbolSize: 5, data: pts.filter((r) => r.is_historical).map((r) => [r.ts_ms, r.value]) },
    ],
  };

  return (
    <>
      <PageHeader title="데이터 탐색" code="H8">
        <Switch label="실시간 갱신" checked={live} onChange={(e) => setLive(e.currentTarget.checked)} />
      </PageHeader>
      <Grid>
        <Grid.Col span={{ base: 12, lg: 6 }}>
          <Paper withBorder radius="md">
            <Table striped highlightOnHover fz="sm">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>자산</Table.Th>
                  <Table.Th>메트릭</Table.Th>
                  <Table.Th>값</Table.Th>
                  <Table.Th>품질</Table.Th>
                  <Table.Th>시각</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(latest.data ?? []).map((r) => (
                  <Table.Tr key={`${r.asset_id}|${r.metric_id}`} style={{ cursor: 'pointer' }}
                    bg={sel?.assetId === r.asset_id && sel.metricId === r.metric_id ? 'var(--mantine-color-blue-0)' : undefined}
                    onClick={() => setSel({ assetId: r.asset_id, metricId: r.metric_id })}>
                    <Table.Td>
                      <Text ff="monospace" size="xs">{r.asset_id}</Text>
                      <Text size="xs" c="dimmed">{name(r.asset_id)}</Text>
                    </Table.Td>
                    <Table.Td>{r.metric_id}</Table.Td>
                    <Table.Td>{fmtValue(r.value)} {r.unit ?? ''}</Table.Td>
                    <Table.Td><StatusBadge status={r.quality} /></Table.Td>
                    <Table.Td title={fmtTs(r.ts_ms)}>{fmtAgo(r.ts_ms)}</Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
            {(latest.data ?? []).length === 0 && <Text c="dimmed" p="md" size="sm">수집된 표준 데이터 없음</Text>}
          </Paper>
        </Grid.Col>
        <Grid.Col span={{ base: 12, lg: 6 }}>
          <Paper withBorder p="md" radius="md">
            <Title order={5} mb="xs">{sel ? `${sel.assetId} / ${sel.metricId} — 최근 ${hist.data?.length ?? 0}건` : '메트릭을 선택하세요'}</Title>
            {sel && <ReactECharts option={option} style={{ height: 320 }} notMerge />}
            {sel && hist.data?.[0] && (
              <Text size="xs" c="dimmed">원천: {hist.data[0].edge_node_id} / {hist.data[0].device_id} / {hist.data[0].source_metric}</Text>
            )}
          </Paper>
        </Grid.Col>
      </Grid>
    </>
  );
}

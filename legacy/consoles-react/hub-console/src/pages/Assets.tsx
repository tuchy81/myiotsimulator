import { Anchor, Button, Group, Modal, NumberInput, Paper, Select, Stack, Table, Tabs, Text, TextInput } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, ConfirmButton, fmtAgo, fmtTs, PageHeader, StatusBadge, useHasRole } from '@myiot/ui';
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { siteQs, useSite } from '../site';
import type { Asset, Binding, StdMetric, Unmapped } from '../types';
import { fmtValue, isoToMs, notifyError, notifyOk } from '../util';

interface BindingForm {
  edgeNodeId: string;
  deviceId: string;
  sourceMetric: string;
  assetId: string | null;
  metricId: string | null;
  scale: number | string;
  offset: number | string;
}

const EMPTY: BindingForm = { edgeNodeId: '', deviceId: '', sourceMetric: '', assetId: null, metricId: null, scale: 1, offset: 0 };

export function AssetsPage() {
  const { site } = useSite();
  const op = useHasRole('OPERATOR');
  const assets = useQuery({ queryKey: ['assets', site], queryFn: () => api.get<Asset[]>(`/api/assets?${siteQs(site)}`) });
  const metrics = useQuery({ queryKey: ['metrics'], queryFn: () => api.get<StdMetric[]>('/api/assets/metrics') });
  const bindings = useQuery({ queryKey: ['bindings'], queryFn: () => api.get<Binding[]>('/api/assets/bindings') });
  const unmapped = useQuery({ queryKey: ['unmapped', site], queryFn: () => api.get<Unmapped[]>(`/api/admin/unmapped?${siteQs(site)}`), refetchInterval: 10_000 });

  const [bindForm, setBindForm] = useState<BindingForm | null>(null);
  const [assetForm, setAssetForm] = useState<{ displayName: string; site: string; area: string; line: string; slug: string } | null>(null);
  const [metricForm, setMetricForm] = useState<{ metricId: string; unsName: string; dataType: string; unit: string; kind: string } | null>(null);
  const [transfer, setTransfer] = useState<{ fromEdge: string; toEdge: string; deviceId: string } | null>(null);
  const [lastCreated, setLastCreated] = useState<string | null>(null);

  const refetchAll = () => {
    assets.refetch();
    metrics.refetch();
    bindings.refetch();
    unmapped.refetch();
  };
  const run = (fn: () => Promise<unknown>, ok: string, after?: () => void) => async () => {
    try {
      await fn();
      notifyOk(ok);
      after?.();
      refetchAll();
    } catch (e) {
      notifyError(e);
    }
  };
  const assetOptions = (assets.data ?? []).map((a) => ({ value: a.asset_id, label: `${a.asset_id} ${a.display_name}` }));
  const metricOptions = (metrics.data ?? []).map((m) => ({ value: m.metric_id, label: `${m.metric_id}${m.unit ? ` (${m.unit})` : ''}` }));
  const shownBindings = (bindings.data ?? []).filter((b) => !site || (assets.data ?? []).some((a) => a.asset_id === b.asset_id));

  return (
    <>
      <PageHeader title="자산 매핑" code="H6" />
      <Tabs defaultValue={(unmapped.data ?? []).length ? 'unmapped' : 'bindings'} keepMounted={false}>
        <Tabs.List mb="sm">
          <Tabs.Tab value="unmapped">미매핑 태그 {unmapped.data?.length ? `(${unmapped.data.length})` : ''}</Tabs.Tab>
          <Tabs.Tab value="bindings">바인딩</Tabs.Tab>
          <Tabs.Tab value="assets">자산</Tabs.Tab>
          <Tabs.Tab value="metrics">메트릭 사전</Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="unmapped">
          <Text size="sm" c="dimmed" mb="xs">
            DLQ <b>E_UNMAPPED</b>로 간 장비 태그입니다. 바인딩을 만든 뒤 <Anchor component={Link} to="/dlq">DLQ</Anchor>에서 재처리하면 iiot.std로 나갑니다.
          </Text>
          {lastCreated && <Text size="sm" c="green" mb="xs">바인딩 생성됨: {lastCreated} → <Anchor component={Link} to="/dlq?reason=E_UNMAPPED">DLQ 재처리로 이동</Anchor></Text>}
          <Paper withBorder radius="md">
            <Table striped fz="sm">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>사이트</Table.Th>
                  <Table.Th>엣지 / 장치 / 태그</Table.Th>
                  <Table.Th>마지막 값</Table.Th>
                  <Table.Th>건수</Table.Th>
                  <Table.Th>마지막 수신</Table.Th>
                  <Table.Th />
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(unmapped.data ?? []).map((u) => (
                  <Table.Tr key={`${u.edgeNodeId}/${u.deviceId}/${u.sourceMetric}`}>
                    <Table.Td>{u.site}</Table.Td>
                    <Table.Td><Text ff="monospace" size="xs">{u.edgeNodeId} / {u.deviceId} / {u.sourceMetric}</Text></Table.Td>
                    <Table.Td>{fmtValue(u.lastValue)} {u.unit ?? ''}</Table.Td>
                    <Table.Td>{u.count}</Table.Td>
                    <Table.Td>{fmtAgo(u.lastSeen)}</Table.Td>
                    <Table.Td>
                      {op && (
                        <Button size="compact-xs" onClick={() => setBindForm({ ...EMPTY, edgeNodeId: u.edgeNodeId, deviceId: u.deviceId, sourceMetric: u.sourceMetric })}>
                          바인딩 생성
                        </Button>
                      )}
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
            {(unmapped.data ?? []).length === 0 && <Text c="dimmed" p="md" size="sm">미매핑 태그 없음</Text>}
          </Paper>
        </Tabs.Panel>

        <Tabs.Panel value="bindings">
          {op && (
            <Group mb="xs" gap="xs">
              <Button size="xs" onClick={() => setBindForm(EMPTY)}>바인딩 생성</Button>
              <Button size="xs" variant="light" onClick={() => setTransfer({ fromEdge: '', toEdge: '', deviceId: '' })}>엣지 교체 (바인딩 이관)</Button>
            </Group>
          )}
          <Paper withBorder radius="md">
            <Table striped fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>장비 키 (edge / device / 태그)</Table.Th>
                  <Table.Th>자산 키</Table.Th>
                  <Table.Th>scale / offset</Table.Th>
                  <Table.Th>유효기간</Table.Th>
                  <Table.Th />
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {shownBindings.map((b) => (
                  <Table.Tr key={b.id} c={b.valid_to ? 'dimmed' : undefined}>
                    <Table.Td><Text ff="monospace" size="xs">{b.edge_node_id} / {b.device_id} / {b.source_metric}</Text></Table.Td>
                    <Table.Td><Text ff="monospace" size="xs">{b.asset_id} / {b.metric_id}</Text></Table.Td>
                    <Table.Td>{b.value_scale} / {b.value_offset}</Table.Td>
                    <Table.Td>{fmtTs(isoToMs(b.valid_from)).slice(0, 16)} ~ {b.valid_to ? fmtTs(isoToMs(b.valid_to)).slice(0, 16) : ''}</Table.Td>
                    <Table.Td>
                      {op && !b.valid_to && (
                        <ConfirmButton size="compact-xs" variant="subtle" confirmTitle="바인딩 종료" confirmText="지금 시각으로 valid_to를 설정합니다. 이후 데이터는 E_UNMAPPED가 됩니다."
                          onConfirm={run(() => api.post(`/api/assets/bindings/${b.id}/close`), '바인딩 종료')}>종료</ConfirmButton>
                      )}
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Paper>
        </Tabs.Panel>

        <Tabs.Panel value="assets">
          {op && <Button size="xs" mb="xs" onClick={() => setAssetForm({ displayName: '', site: site ?? '', area: '', line: '', slug: '' })}>자산 등록</Button>}
          <Paper withBorder radius="md">
            <Table striped fz="sm">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>asset_id</Table.Th>
                  <Table.Th>표시명</Table.Th>
                  <Table.Th>사이트 / 구역 / 라인</Table.Th>
                  <Table.Th>slug</Table.Th>
                  <Table.Th>현재 바인딩</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(assets.data ?? []).map((a) => (
                  <Table.Tr key={a.asset_id}>
                    <Table.Td><Text ff="monospace" size="sm">{a.asset_id}</Text></Table.Td>
                    <Table.Td>{a.display_name}</Table.Td>
                    <Table.Td>{[a.site, a.area, a.line].filter(Boolean).join(' / ')}</Table.Td>
                    <Table.Td>{a.slug}</Table.Td>
                    <Table.Td>{a.active_bindings}</Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Paper>
        </Tabs.Panel>

        <Tabs.Panel value="metrics">
          {op && <Button size="xs" mb="xs" onClick={() => setMetricForm({ metricId: '', unsName: '', dataType: 'float', unit: '', kind: 'state' })}>메트릭 등록·수정</Button>}
          <Paper withBorder radius="md">
            <Table striped fz="sm">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>metric_id</Table.Th>
                  <Table.Th>uns_name</Table.Th>
                  <Table.Th>타입</Table.Th>
                  <Table.Th>단위</Table.Th>
                  <Table.Th>kind</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(metrics.data ?? []).map((m) => (
                  <Table.Tr key={m.metric_id} style={{ cursor: op ? 'pointer' : undefined }}
                    onClick={() => op && setMetricForm({ metricId: m.metric_id, unsName: m.uns_name ?? '', dataType: m.data_type, unit: m.unit ?? '', kind: m.kind })}>
                    <Table.Td><Text ff="monospace" size="sm">{m.metric_id}</Text></Table.Td>
                    <Table.Td>{m.uns_name}</Table.Td>
                    <Table.Td>{m.data_type}</Table.Td>
                    <Table.Td>{m.unit}</Table.Td>
                    <Table.Td><StatusBadge status={m.kind === 'state' ? 'REGISTERED' : 'DISCOVERED'} label={m.kind} /></Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Paper>
        </Tabs.Panel>
      </Tabs>

      <Modal opened={!!bindForm} onClose={() => setBindForm(null)} title="바인딩 생성">
        {bindForm && (
          <Stack>
            <Group grow>
              <TextInput label="edge_node_id" value={bindForm.edgeNodeId} onChange={(e) => setBindForm({ ...bindForm, edgeNodeId: e.currentTarget.value })} />
              <TextInput label="device_id" value={bindForm.deviceId} onChange={(e) => setBindForm({ ...bindForm, deviceId: e.currentTarget.value })} />
            </Group>
            <TextInput label="source_metric (로컬 태그)" value={bindForm.sourceMetric} onChange={(e) => setBindForm({ ...bindForm, sourceMetric: e.currentTarget.value })} />
            <Select label="자산" searchable data={assetOptions} value={bindForm.assetId} onChange={(v) => setBindForm({ ...bindForm, assetId: v })} />
            <Select label="표준 메트릭" searchable data={metricOptions} value={bindForm.metricId} onChange={(v) => setBindForm({ ...bindForm, metricId: v })} />
            <Group grow>
              <NumberInput label="scale" value={bindForm.scale} onChange={(v) => setBindForm({ ...bindForm, scale: v })} decimalScale={6} />
              <NumberInput label="offset" value={bindForm.offset} onChange={(v) => setBindForm({ ...bindForm, offset: v })} decimalScale={6} />
            </Group>
            <Text size="xs" c="dimmed">valid_from = 지금. 같은 장비 키의 유효기간이 겹치면 거부됩니다.</Text>
            <Button
              onClick={run(
                () => api.post('/api/assets/bindings', { ...bindForm, scale: Number(bindForm.scale), offset: Number(bindForm.offset) }),
                '바인딩 생성',
                () => {
                  setLastCreated(`${bindForm.edgeNodeId}/${bindForm.deviceId}/${bindForm.sourceMetric}`);
                  setBindForm(null);
                },
              )}
            >
              생성
            </Button>
          </Stack>
        )}
      </Modal>

      <Modal opened={!!assetForm} onClose={() => setAssetForm(null)} title="자산 등록">
        {assetForm && (
          <Stack>
            <TextInput label="표시명" value={assetForm.displayName} onChange={(e) => setAssetForm({ ...assetForm, displayName: e.currentTarget.value })} />
            <TextInput label="사이트" value={assetForm.site} onChange={(e) => setAssetForm({ ...assetForm, site: e.currentTarget.value })} />
            <Group grow>
              <TextInput label="구역" value={assetForm.area} onChange={(e) => setAssetForm({ ...assetForm, area: e.currentTarget.value })} />
              <TextInput label="라인" value={assetForm.line} onChange={(e) => setAssetForm({ ...assetForm, line: e.currentTarget.value })} />
            </Group>
            <TextInput label="slug" description="영소문자·숫자·하이픈" value={assetForm.slug} onChange={(e) => setAssetForm({ ...assetForm, slug: e.currentTarget.value })} />
            <Text size="xs" c="dimmed">asset_id는 자동 채번됩니다 (AST-000000, 불변).</Text>
            <Button onClick={run(() => api.post('/api/assets', assetForm), '자산 등록', () => setAssetForm(null))}>등록</Button>
          </Stack>
        )}
      </Modal>

      <Modal opened={!!metricForm} onClose={() => setMetricForm(null)} title="메트릭 등록·수정">
        {metricForm && (
          <Stack>
            <TextInput label="metric_id" value={metricForm.metricId} onChange={(e) => setMetricForm({ ...metricForm, metricId: e.currentTarget.value.toUpperCase() })} />
            <TextInput label="uns_name" value={metricForm.unsName} onChange={(e) => setMetricForm({ ...metricForm, unsName: e.currentTarget.value })} />
            <Group grow>
              <Select label="타입" data={['float', 'int', 'bool', 'enum', 'string']} value={metricForm.dataType} onChange={(v) => setMetricForm({ ...metricForm, dataType: v ?? 'float' })} />
              <TextInput label="단위" value={metricForm.unit} onChange={(e) => setMetricForm({ ...metricForm, unit: e.currentTarget.value })} />
              <Select label="kind" data={['state', 'event']} value={metricForm.kind} onChange={(v) => setMetricForm({ ...metricForm, kind: v ?? 'state' })} />
            </Group>
            <Button onClick={run(() => api.post('/api/assets/metrics', metricForm), '메트릭 저장', () => setMetricForm(null))}>저장</Button>
          </Stack>
        )}
      </Modal>

      <Modal opened={!!transfer} onClose={() => setTransfer(null)} title="엣지 교체 — 바인딩 이관">
        {transfer && (
          <Stack>
            <TextInput label="구 엣지" value={transfer.fromEdge} onChange={(e) => setTransfer({ ...transfer, fromEdge: e.currentTarget.value })} />
            <TextInput label="신 엣지" value={transfer.toEdge} onChange={(e) => setTransfer({ ...transfer, toEdge: e.currentTarget.value })} />
            <TextInput label="장치 (비우면 전체)" value={transfer.deviceId} onChange={(e) => setTransfer({ ...transfer, deviceId: e.currentTarget.value })} />
            <Text size="xs" c="dimmed">구 엣지의 현재 바인딩을 지금 시각으로 닫고 같은 자산 키로 신 엣지에 엽니다. 자산 ID는 그대로입니다.</Text>
            <Button
              onClick={run(
                () => api.post('/api/assets/bindings/transfer', { ...transfer, deviceId: transfer.deviceId || null }),
                '바인딩 이관 완료',
                () => setTransfer(null),
              )}
            >
              이관
            </Button>
          </Stack>
        )}
      </Modal>
    </>
  );
}

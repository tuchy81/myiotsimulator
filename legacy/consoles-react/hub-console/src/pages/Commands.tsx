import { Badge, Button, Code, Drawer, Grid, Group, NumberInput, Paper, Select, SimpleGrid, Stack, Switch, Table, Tabs, Text, TextInput, Timeline, Title } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, ConfirmButton, fmtTs, JsonView, PageHeader, StatusBadge, useHasRole } from '@myiot/ui';
import { useState } from 'react';
import { siteQs, useSite } from '../site';
import type { Asset, Binding, Command, KillSwitch, WritePolicy } from '../types';
import { isoToMs, notifyError, notifyOk } from '../util';

export function CommandsPage() {
  const { site, sites } = useSite();
  const op = useHasRole('OPERATOR');
  const admin = useHasRole('ADMIN');
  const [status, setStatus] = useState<string | null>(null);
  const [selId, setSelId] = useState<string | null>(null);

  const list = useQuery({
    queryKey: ['commands', site, status],
    queryFn: () => api.get<Command[]>(`/api/commands?${siteQs(site)}${status ? `&status=${status}` : ''}`),
    refetchInterval: 2_000,
  });
  const detail = useQuery({
    queryKey: ['command', selId],
    enabled: !!selId,
    queryFn: () => api.get<Command>(`/api/commands/${selId}`),
    refetchInterval: 1_000,
  });
  const killSwitches = useQuery({ queryKey: ['kill'], queryFn: () => api.get<KillSwitch[]>('/api/commands/kill-switch') });
  const policies = useQuery({ queryKey: ['policies'], queryFn: () => api.get<WritePolicy[]>('/api/commands/write-policy') });
  const signing = useQuery({ queryKey: ['signing'], queryFn: () => api.get<{ kid: string; alg: string; publicKeyPem: string }>('/api/commands/signing-key') });

  const ksOn = (scope: string) => killSwitches.data?.find((k) => k.scope === scope)?.enabled ?? false;
  const setKs = async (scope: string, enabled: boolean) => {
    try {
      await api.put('/api/commands/kill-switch', { scope, enabled });
      notifyOk(`킬 스위치 ${scope} ${enabled ? 'ON' : 'OFF'}`);
      killSwitches.refetch();
    } catch (e) {
      notifyError(e);
    }
  };

  return (
    <>
      <PageHeader title="명령" code="H9">
        {ksOn('GLOBAL') && <Badge color="red" size="lg">전역 킬 스위치 ON</Badge>}
      </PageHeader>
      <Grid>
        <Grid.Col span={{ base: 12, lg: 4 }}>
          {op ? <CommandForm onSent={(id) => { setSelId(id); list.refetch(); }} policies={policies.data ?? []} /> : <Text c="dimmed">명령 발행은 OPERATOR 이상만 할 수 있습니다.</Text>}
        </Grid.Col>
        <Grid.Col span={{ base: 12, lg: 8 }}>
          <Tabs defaultValue="list">
            <Tabs.List mb="sm">
              <Tabs.Tab value="list">명령 목록</Tabs.Tab>
              <Tabs.Tab value="policy">write_policy</Tabs.Tab>
              <Tabs.Tab value="kill">킬 스위치</Tabs.Tab>
              <Tabs.Tab value="key">서명 키</Tabs.Tab>
            </Tabs.List>
            <Tabs.Panel value="list">
              <Select size="xs" w={200} mb="xs" clearable placeholder="상태 전체" value={status} onChange={setStatus}
                data={['SENT', 'RECEIVED', 'EXECUTED', 'VERIFIED', 'REJECTED', 'REJECTED_HUB', 'NO_ACK', 'TIMEOUT', 'EXPIRED']} />
              <Paper withBorder radius="md">
                <Table striped highlightOnHover fz="xs">
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>생성</Table.Th>
                      <Table.Th>대상</Table.Th>
                      <Table.Th>값</Table.Th>
                      <Table.Th>상태</Table.Th>
                      <Table.Th>사유</Table.Th>
                      <Table.Th>요청자</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {(list.data ?? []).map((c) => (
                      <Table.Tr key={c.command_id} style={{ cursor: 'pointer' }} onClick={() => setSelId(c.command_id)}>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>{fmtTs(isoToMs(c.created_at))}</Table.Td>
                        <Table.Td>
                          <Text size="xs">{c.asset_id ? `${c.asset_id} / ${c.metric_id}` : '-'}</Text>
                          <Text size="xs" c="dimmed" ff="monospace">{c.edge_node_id}/{c.device_id}/{c.tag}</Text>
                        </Table.Td>
                        <Table.Td>{c.value_json}</Table.Td>
                        <Table.Td><StatusBadge status={c.status} /></Table.Td>
                        <Table.Td>{c.reason_code}</Table.Td>
                        <Table.Td>{c.requested_by}</Table.Td>
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </Paper>
            </Tabs.Panel>
            <Tabs.Panel value="policy">
              <PolicyPanel policies={policies.data ?? []} editable={admin} onChange={() => policies.refetch()} />
            </Tabs.Panel>
            <Tabs.Panel value="kill">
              <Paper withBorder p="md" radius="md">
                <Text size="sm" c="dimmed" mb="sm">켜지면 해당 범위의 명령은 Kafka로 발행되지 않고 REJECTED_HUB (E_KILL_SWITCH)로 끝납니다.</Text>
                <Stack>
                  {['GLOBAL', ...sites.map((s) => s.site_code)].map((scope) => (
                    <Group key={scope} justify="space-between">
                      <Text>{scope === 'GLOBAL' ? '전역' : scope}</Text>
                      {admin ? (
                        <ConfirmButton size="xs" color={ksOn(scope) ? 'green' : 'red'} variant={ksOn(scope) ? 'light' : 'filled'}
                          confirmTitle={`킬 스위치 ${scope}`} confirmText={ksOn(scope) ? '킬 스위치를 끄고 명령 발행을 허용합니다.' : '킬 스위치를 켜고 명령 발행을 막습니다.'}
                          onConfirm={() => setKs(scope, !ksOn(scope))}>
                          {ksOn(scope) ? 'ON → 끄기' : 'OFF → 켜기'}
                        </ConfirmButton>
                      ) : (
                        <StatusBadge status={ksOn(scope) ? 'OFFLINE' : 'ONLINE'} label={ksOn(scope) ? 'ON' : 'OFF'} />
                      )}
                    </Group>
                  ))}
                </Stack>
              </Paper>
            </Tabs.Panel>
            <Tabs.Panel value="key">
              <Paper withBorder p="md" radius="md">
                <Text size="sm">kid <b>{signing.data?.kid}</b> · {signing.data?.alg} (Ed25519, MVP 로컬 키 파일)</Text>
                <Code block mt="sm">{signing.data?.publicKeyPem}</Code>
              </Paper>
            </Tabs.Panel>
          </Tabs>
        </Grid.Col>
      </Grid>
      <Drawer opened={!!selId} onClose={() => setSelId(null)} position="right" size="xl" title="명령 상세">
        {detail.data && <CommandDetail c={detail.data} />}
      </Drawer>
    </>
  );
}

function CommandForm({ onSent, policies }: { onSent: (id: string) => void; policies: WritePolicy[] }) {
  const { site } = useSite();
  const [assetId, setAssetId] = useState<string | null>(null);
  const [metricId, setMetricId] = useState<string | null>(null);
  const [value, setValue] = useState<number | string>('');
  const [ttl, setTtl] = useState<number | string>(10);
  const [reason, setReason] = useState('');
  const assets = useQuery({ queryKey: ['assets', site], queryFn: () => api.get<Asset[]>(`/api/assets?${siteQs(site)}`) });
  const bindings = useQuery({
    queryKey: ['bindings', assetId],
    enabled: !!assetId,
    queryFn: () => api.get<Binding[]>(`/api/assets/bindings?assetId=${assetId}`),
  });
  const metricIds = [...new Set((bindings.data ?? []).filter((b) => !b.valid_to).map((b) => b.metric_id))];
  const binding = (bindings.data ?? []).find((b) => !b.valid_to && b.metric_id === metricId);
  const policy = policies.find((p) => p.asset_id === assetId && p.metric_id === metricId);

  const submit = async () => {
    try {
      const c = await api.post<Command>('/api/commands', {
        target: { assetId, metricId },
        action: 'WRITE',
        value: typeof value === 'number' ? value : Number(value),
        ttlSec: Number(ttl),
        reason,
      });
      if (c.status === 'REJECTED_HUB') notifyError(new Error(`허브 게이트 거부: ${c.reason_code}`));
      else notifyOk(`명령 ${c.status}`);
      onSent(c.command_id);
    } catch (e) {
      notifyError(e);
    }
  };

  return (
    <Paper withBorder p="md" radius="md">
      <Title order={5} mb="sm">명령 발행</Title>
      <Stack gap="sm">
        <Select label="자산" searchable value={assetId} onChange={(v) => { setAssetId(v); setMetricId(null); }}
          data={(assets.data ?? []).map((a) => ({ value: a.asset_id, label: `${a.asset_id} ${a.display_name}` }))} />
        <Select label="메트릭" value={metricId} onChange={setMetricId} data={metricIds} disabled={!assetId} />
        {binding && <Text size="xs" c="dimmed" ff="monospace">→ {binding.edge_node_id} / {binding.device_id} / {binding.source_metric}</Text>}
        {metricId && (
          <Text size="xs" c={policy?.enabled ? 'dimmed' : 'red'}>
            {policy?.enabled ? `write_policy 허용 범위 ${policy.min_value ?? '-∞'} ~ ${policy.max_value ?? '∞'}` : 'write_policy 없음: 허브에서 E_POLICY로 거부됩니다'}
          </Text>
        )}
        <NumberInput label="값" value={value} onChange={setValue} decimalScale={4} />
        <NumberInput label="TTL (초)" value={ttl} onChange={setTtl} min={1} max={300} />
        <TextInput label="사유" value={reason} onChange={(e) => setReason(e.currentTarget.value)} />
        <ConfirmButton color="blue" disabled={!assetId || !metricId || value === ''} confirmTitle="명령 발행"
          confirmText={`${assetId} / ${metricId} = ${value} (TTL ${ttl}초)를 서명해 발행합니다.`} onConfirm={submit}>
          서명 후 발행
        </ConfirmButton>
      </Stack>
    </Paper>
  );
}

function CommandDetail({ c }: { c: Command }) {
  const stageIdx = ['SENT', 'RECEIVED', 'EXECUTED', 'VERIFIED'].indexOf(c.status);
  return (
    <Stack>
      <Group>
        <StatusBadge status={c.status} />
        {c.reason_code && <Badge color="red" variant="outline">{c.reason_code}</Badge>}
        <Text size="xs" ff="monospace">{c.command_id}</Text>
      </Group>
      <SimpleGrid cols={2}>
        <div><Text size="xs" c="dimmed">자산 키</Text><Text size="sm">{c.asset_id} / {c.metric_id}</Text></div>
        <div><Text size="xs" c="dimmed">장비 키</Text><Text size="sm" ff="monospace">{c.site} / {c.edge_node_id} / {c.device_id} / {c.tag}</Text></div>
        <div><Text size="xs" c="dimmed">값 · TTL</Text><Text size="sm">{c.value_json} · {c.ttl_sec}초</Text></div>
        <div><Text size="xs" c="dimmed">요청자 · 사유</Text><Text size="sm">{c.requested_by} · {c.reason || '-'}</Text></div>
      </SimpleGrid>
      <Title order={6}>stage 타임라인</Title>
      <Timeline active={stageIdx} bulletSize={16} lineWidth={2}>
        <Timeline.Item title="CREATED"><Text size="xs" c="dimmed">{fmtTs(isoToMs(c.created_at))}</Text></Timeline.Item>
        {c.sent_at && <Timeline.Item title="SENT (Kafka)"><Text size="xs" c="dimmed">{fmtTs(isoToMs(c.sent_at))}</Text></Timeline.Item>}
        {(c.stages ?? []).map((s) => (
          <Timeline.Item key={s.stage} title={s.stage} color={s.stage === 'REJECTED' || s.stage === 'EXPIRED' ? 'red' : undefined}>
            <Text size="xs" c="dimmed">
              수신 {fmtTs(isoToMs(s.received_at))} · edgeTs {fmtTs(s.edge_ts)}
              {s.reason_code ? ` · ${s.reason_code}` : ''}
              {s.readback_value ? ` · readback ${s.readback_value}` : ''}
            </Text>
          </Timeline.Item>
        ))}
        {['NO_ACK', 'TIMEOUT', 'REJECTED_HUB'].includes(c.status) && (
          <Timeline.Item title={c.status} color="red"><Text size="xs" c="dimmed">{c.reason_code ?? ''}</Text></Timeline.Item>
        )}
      </Timeline>
      {c.jwsDecoded && (
        <>
          <Title order={6}>JWS (헤더·클레임)</Title>
          <JsonView value={c.jwsDecoded} />
          <Text size="xs" c="dimmed" style={{ wordBreak: 'break-all' }} ff="monospace">{c.jws}</Text>
        </>
      )}
    </Stack>
  );
}

function PolicyPanel({ policies, editable, onChange }: { policies: WritePolicy[]; editable: boolean; onChange: () => void }) {
  const [form, setForm] = useState({ assetId: '', metricId: '', min: '' as number | string, max: '' as number | string, enabled: true });
  const save = async () => {
    try {
      await api.put('/api/commands/write-policy', {
        assetId: form.assetId,
        metricId: form.metricId,
        min: form.min === '' ? null : Number(form.min),
        max: form.max === '' ? null : Number(form.max),
        enabled: form.enabled,
      });
      notifyOk('write_policy 저장');
      onChange();
    } catch (e) {
      notifyError(e);
    }
  };
  return (
    <Paper withBorder p="md" radius="md">
      <Table fz="sm" mb="md">
        <Table.Thead>
          <Table.Tr>
            <Table.Th>자산</Table.Th>
            <Table.Th>메트릭</Table.Th>
            <Table.Th>min</Table.Th>
            <Table.Th>max</Table.Th>
            <Table.Th>사용</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {policies.map((p) => (
            <Table.Tr key={`${p.asset_id}/${p.metric_id}`} style={{ cursor: editable ? 'pointer' : undefined }}
              onClick={() => editable && setForm({ assetId: p.asset_id, metricId: p.metric_id, min: p.min_value ?? '', max: p.max_value ?? '', enabled: p.enabled })}>
              <Table.Td>{p.asset_id}</Table.Td>
              <Table.Td>{p.metric_id}</Table.Td>
              <Table.Td>{p.min_value ?? '-'}</Table.Td>
              <Table.Td>{p.max_value ?? '-'}</Table.Td>
              <Table.Td><StatusBadge status={p.enabled ? 'ONLINE' : 'OFFLINE'} label={p.enabled ? '허용' : '차단'} /></Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
      {editable && (
        <Group align="end">
          <TextInput label="asset_id" w={130} value={form.assetId} onChange={(e) => setForm({ ...form, assetId: e.currentTarget.value })} />
          <TextInput label="metric_id" w={150} value={form.metricId} onChange={(e) => setForm({ ...form, metricId: e.currentTarget.value })} />
          <NumberInput label="min" w={90} value={form.min} onChange={(v) => setForm({ ...form, min: v })} />
          <NumberInput label="max" w={90} value={form.max} onChange={(v) => setForm({ ...form, max: v })} />
          <Switch label="허용" checked={form.enabled} onChange={(e) => setForm({ ...form, enabled: e.currentTarget.checked })} />
          <Button size="sm" onClick={save}>저장</Button>
        </Group>
      )}
    </Paper>
  );
}

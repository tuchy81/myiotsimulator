import { Badge, Button, Checkbox, Drawer, Group, Paper, Select, Table, Text } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, fmtTs, PageHeader, useHasRole } from '@myiot/ui';
import { useEffect, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { useSite } from '../site';
import type { KafkaMessage } from '../types';
import { notifyError, notifyOk } from '../util';
import { MessageDetail } from './MessageDetail';

interface DlqResponse {
  records: KafkaMessage[];
  byReasonLastHour: Record<string, number>;
}

export function DlqPage() {
  const { site: globalSite, sites } = useSite();
  const op = useHasRole('OPERATOR');
  const [params, setParams] = useSearchParams();
  const [site, setSite] = useState<string | null>(globalSite);
  const reason = params.get('reason');
  const [checked, setChecked] = useState<Set<string>>(new Set());
  const [sel, setSel] = useState<KafkaMessage | null>(null);
  useEffect(() => {
    if (!site && sites.length) setSite(globalSite ?? sites[0].site_code);
  }, [sites, site, globalSite]);

  const q = useQuery({
    queryKey: ['dlq', site, reason],
    enabled: !!site,
    queryFn: () => api.get<DlqResponse>(`/api/admin/dlq/${site}?limit=200${reason ? `&reason=${reason}` : ''}`),
    refetchInterval: 10_000,
  });
  const k = (m: KafkaMessage) => `${m.partition}:${m.offset}`;
  const rows = q.data?.records ?? [];
  const toggle = (id: string) => {
    const n = new Set(checked);
    if (n.has(id)) n.delete(id);
    else n.add(id);
    setChecked(n);
  };
  const replay = async () => {
    try {
      const items = [...checked].map((s) => {
        const [p, o] = s.split(':');
        return { partition: Number(p), offset: Number(o) };
      });
      const r = await api.post<{ requested: number; found: number; succeeded: number }>(`/api/admin/dlq/${site}/replay`, { items });
      notifyOk(`재처리 ${r.requested}건 요청 · ${r.found}건 조회 · ${r.succeeded}건 성공 (실패분은 DLQ에 다시 기록됩니다)`);
      setChecked(new Set());
      q.refetch();
    } catch (e) {
      notifyError(e);
    }
  };

  return (
    <>
      <PageHeader title="DLQ" code="H10">
        <Select size="xs" w={180} value={site} onChange={setSite} data={sites.map((s) => s.site_code)} />
        <Select size="xs" w={160} clearable placeholder="사유 전체" value={reason}
          onChange={(v) => setParams(v ? { reason: v } : {})}
          data={['E_UNMAPPED', 'E_NO_BIRTH', 'E_DECODE', 'E_CONTRACT', 'E_INTERNAL']} />
        {op && <Button size="xs" disabled={checked.size === 0} onClick={replay}>선택 재처리 ({checked.size})</Button>}
      </PageHeader>
      <Group mb="md" gap="xs">
        <Text size="sm" c="dimmed">최근 1시간 사유별:</Text>
        {Object.entries(q.data?.byReasonLastHour ?? {}).map(([r, n]) => (
          <Badge key={r} variant="light" color={r === 'E_UNMAPPED' ? 'orange' : 'red'} style={{ cursor: 'pointer' }} onClick={() => setParams({ reason: r })}>
            {r} {n}
          </Badge>
        ))}
        {Object.keys(q.data?.byReasonLastHour ?? {}).length === 0 && <Text size="sm" c="dimmed">없음</Text>}
      </Group>
      <Paper withBorder radius="md">
        <Table striped highlightOnHover fz="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>
                <Checkbox size="xs" checked={rows.length > 0 && checked.size === rows.length}
                  onChange={(e) => setChecked(e.currentTarget.checked ? new Set(rows.map(k)) : new Set())} />
              </Table.Th>
              <Table.Th>시각</Table.Th>
              <Table.Th>사유</Table.Th>
              <Table.Th>상세</Table.Th>
              <Table.Th>장비</Table.Th>
              <Table.Th>메트릭</Table.Th>
              <Table.Th>원본 위치</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {rows.map((m) => (
              <Table.Tr key={k(m)}>
                <Table.Td><Checkbox size="xs" checked={checked.has(k(m))} onChange={() => toggle(k(m))} /></Table.Td>
                <Table.Td style={{ whiteSpace: 'nowrap', cursor: 'pointer' }} onClick={() => setSel(m)}>{fmtTs(Number(m.headers.dlqTs) || m.timestamp)}</Table.Td>
                <Table.Td><Badge size="xs" color={m.headers.dlqReason === 'E_UNMAPPED' ? 'orange' : 'red'}>{m.headers.dlqReason}</Badge></Table.Td>
                <Table.Td style={{ cursor: 'pointer' }} onClick={() => setSel(m)}><Text size="xs" lineClamp={1}>{m.headers.dlqDetail}</Text></Table.Td>
                <Table.Td><Text ff="monospace" size="xs">{m.headers.edgeNodeId}/{m.headers.deviceId}</Text></Table.Td>
                <Table.Td>{m.headers.sourceMetric ?? '(전체)'}</Table.Td>
                <Table.Td><Text size="xs" c="dimmed">{m.headers.sourceTopic}-{m.headers.sourcePartition}@{m.headers.sourceOffset}</Text></Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
        {rows.length === 0 && <Text c="dimmed" p="md" size="sm">DLQ 레코드 없음</Text>}
      </Paper>
      <Drawer opened={!!sel} onClose={() => setSel(null)} position="right" size="xl" title="DLQ 레코드">
        {sel && <MessageDetail m={sel} />}
      </Drawer>
    </>
  );
}

import { Badge, Button, Grid, Group, Select, Stack, Table, Text, TextInput } from '@mantine/core';
import { api, fmtTs, JsonView, PageHeader, SparkplugView, useSse, type DecodedSparkplug } from '@myiot/ui';
import { useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { Section } from '../common';
import type { EdgeRow, Overview } from '../types';

interface TraceItem {
  ts: number;
  topic: string;
  size: number;
  qos: number;
  retain: boolean;
  msgType?: string;
  edgeNodeId?: string;
  deviceId?: string;
  seq?: number | null;
  kind: 'sparkplug' | 'json' | 'jws' | 'raw';
  decoded: unknown;
  error?: string;
}

const TYPES = ['ALL', 'NBIRTH', 'NDEATH', 'NDATA', 'NCMD', 'DBIRTH', 'DDATA', 'DDEATH', 'cmd/req', 'cmd/ack', 'STATE'];

function buildFilter(site: string, edge: string, type: string) {
  const e = edge || '+';
  switch (type) {
    case 'ALL':
      return edge ? `spBv1.0/${site}/+/${edge}/#` : `spBv1.0/${site}/#`;
    case 'STATE':
      return 'spBv1.0/STATE/#';
    case 'cmd/req':
    case 'cmd/ack':
      return `iiot/v1/${site}/${e}/${type}`;
    case 'NBIRTH':
    case 'NDEATH':
    case 'NDATA':
    case 'NCMD':
      return `spBv1.0/${site}/${type}/${e}`;
    default:
      return `spBv1.0/${site}/${type}/${e}/+`;
  }
}

export function TracePage() {
  const ov = useQuery({ queryKey: ['overview'], queryFn: () => api.get<Overview>('/api/site/overview') });
  const edges = useQuery({ queryKey: ['edges'], queryFn: () => api.get<{ edges: EdgeRow[] }>('/api/site/edges') });
  const site = ov.data?.site ?? '';
  const [edge, setEdge] = useState('');
  const [type, setType] = useState('ALL');
  const [filter, setFilter] = useState('');
  const [active, setActive] = useState<string | null>(null);
  const [selected, setSelected] = useState<TraceItem | null>(null);
  const effective = filter || (site ? buildFilter(site, edge, type) : '');
  const url = useMemo(() => (active ? `/api/site/trace?filter=${encodeURIComponent(active)}` : null), [active]);
  const sse = useSse<TraceItem>(url, 500);

  return (
    <Stack>
      <PageHeader title="메시지 추적" code="S5" />
      <Section title="토픽 필터">
        <Group align="flex-end" wrap="wrap">
          <Select
            label="엣지"
            w={200}
            clearable
            placeholder="전체"
            data={(edges.data?.edges ?? []).map((e) => e.edgeNodeId)}
            value={edge || null}
            onChange={(v) => { setEdge(v ?? ''); setFilter(''); }}
          />
          <Select label="메시지 유형" w={150} data={TYPES} value={type} onChange={(v) => { setType(v ?? 'ALL'); setFilter(''); }} />
          <TextInput label="필터 (직접 입력 가능)" w={420} value={effective} onChange={(e) => setFilter(e.currentTarget.value)} />
          {active ? (
            <Button color="red" onClick={() => setActive(null)}>정지</Button>
          ) : (
            <Button onClick={() => { sse.clear(); setSelected(null); setActive(effective); }} disabled={!effective}>시작</Button>
          )}
          <Button variant="default" onClick={() => sse.setPaused(!sse.paused)} disabled={!active}>
            {sse.paused ? '재개' : '일시정지'}
          </Button>
          <Button variant="default" onClick={() => { sse.clear(); setSelected(null); }}>지우기</Button>
        </Group>
        <Group mt="xs" gap="xs">
          {active && <Badge color={sse.connected ? 'green' : 'orange'} variant="light">{sse.connected ? `추적 중: ${active}` : '연결 중…'}</Badge>}
          {sse.paused && <Badge color="yellow" variant="light">일시정지</Badge>}
          <Text size="xs" c="dimmed">필터는 사이트({site}) 범위로 제한, 동시 세션 5개, 최대 500건 유지</Text>
        </Group>
      </Section>
      <Grid>
        <Grid.Col span={{ base: 12, lg: 6 }}>
          <Section title={`메시지 ${sse.items.length}건`}>
            <Table.ScrollContainer minWidth={500} mah={600}>
              <Table striped highlightOnHover fz="xs" stickyHeader>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>시각</Table.Th>
                    <Table.Th>유형</Table.Th>
                    <Table.Th>토픽</Table.Th>
                    <Table.Th>seq</Table.Th>
                    <Table.Th>크기</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {sse.items.map((m, i) => (
                    <Table.Tr
                      key={`${m.ts}-${i}`}
                      onClick={() => setSelected(m)}
                      bg={selected === m ? 'var(--mantine-color-blue-0)' : undefined}
                      style={{ cursor: 'pointer' }}
                    >
                      <Table.Td>{fmtTs(m.ts).slice(11)}</Table.Td>
                      <Table.Td><Badge size="xs" variant="light">{m.msgType ?? m.kind}</Badge></Table.Td>
                      <Table.Td style={{ wordBreak: 'break-all' }}>{m.topic}</Table.Td>
                      <Table.Td>{m.seq ?? '-'}</Table.Td>
                      <Table.Td>{m.size}B</Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            </Table.ScrollContainer>
          </Section>
        </Grid.Col>
        <Grid.Col span={{ base: 12, lg: 6 }}>
          <Section title="상세">
            {selected ? (
              <Stack gap="xs">
                <Text size="sm" style={{ wordBreak: 'break-all' }}><code>{selected.topic}</code></Text>
                <Text size="xs" c="dimmed">
                  {fmtTs(selected.ts)} · QoS {selected.qos} · retain {String(selected.retain)} · {selected.size} bytes
                </Text>
                {selected.error && <Text c="red" size="sm">디코드 실패: {selected.error}</Text>}
                {selected.kind === 'sparkplug' && <SparkplugView payload={selected.decoded as DecodedSparkplug} />}
                {selected.kind === 'jws' && (
                  <>
                    <Text size="xs" c="dimmed">JWS 헤더·클레임 디코드 (서명은 검증하지 않음 — 검증은 엣지 C04만)</Text>
                    <JsonView value={selected.decoded} />
                  </>
                )}
                {(selected.kind === 'json' || selected.kind === 'raw') && <JsonView value={selected.decoded} />}
              </Stack>
            ) : (
              <Text c="dimmed" size="sm">왼쪽 목록에서 메시지를 선택하세요</Text>
            )}
          </Section>
        </Grid.Col>
      </Grid>
    </Stack>
  );
}

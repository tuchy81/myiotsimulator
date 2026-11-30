import { Badge, Button, Drawer, Group, NumberInput, Paper, Select, Switch, Table, Text, TextInput } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { api, fmtTs, PageHeader, qs, useSse } from '@myiot/ui';
import { useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import type { KafkaMessage, TopicInfo } from '../types';
import { MessageDetail } from './MessageDetail';

function summary(m: KafkaMessage) {
  if (m.format === 'sparkplug') {
    const v = m.value as { seq?: number; metrics?: { name?: string; alias?: number; value?: unknown; isHistorical?: boolean }[] };
    const ms = v.metrics ?? [];
    const hist = ms.some((x) => x.isHistorical) ? ' [historical]' : '';
    return `seq ${v.seq ?? '-'} · ${ms.length} metrics: ${ms.slice(0, 3).map((x) => `${x.name ?? '#' + x.alias}=${String(x.value)}`).join(', ')}${hist}`;
  }
  const s = typeof m.value === 'string' ? m.value : JSON.stringify(m.value);
  return s && s.length > 140 ? s.slice(0, 140) + '…' : s;
}

export function MessagesPage() {
  const [params, setParams] = useSearchParams();
  const topic = params.get('topic');
  const [partition, setPartition] = useState<string | null>(null);
  const [offset, setOffset] = useState<number | string>('');
  const [limit, setLimit] = useState<number | string>(50);
  const [key, setKey] = useState('');
  const [decode, setDecode] = useState<string | null>('auto');
  const [live, setLive] = useState(false);
  const [sel, setSel] = useState<KafkaMessage | null>(null);

  const topics = useQuery({ queryKey: ['topics'], queryFn: () => api.get<{ topics: TopicInfo[] }>('/api/admin/kafka/topics') });
  const tinfo = topics.data?.topics.find((t) => t.name === topic);
  const decodeParam = decode === 'auto' ? undefined : decode;
  const q = useQuery({
    queryKey: ['messages', topic, partition, offset, limit, key, decode],
    enabled: !!topic && !live,
    queryFn: () =>
      api.get<KafkaMessage[]>(
        `/api/admin/kafka/topics/${encodeURIComponent(topic!)}/messages${qs({
          partition: partition ?? undefined,
          offset: offset === '' ? undefined : offset,
          limit,
          key,
          decode: decodeParam,
        })}`,
      ),
  });
  const sse = useSse<KafkaMessage>(live && topic ? `/api/admin/kafka/topics/${encodeURIComponent(topic)}/tail${qs({ decode: decodeParam })}` : null, 500);
  const rows = (live ? sse.items : q.data ?? []).filter((m) => !live || !key || (m.key ?? '').includes(key));

  return (
    <>
      <PageHeader title="메시지 브라우저" code="H3" />
      <Paper withBorder p="sm" radius="md" mb="md">
        <Group align="end" wrap="wrap">
          <Select
            label="토픽"
            w={300}
            searchable
            value={topic}
            onChange={(v) => {
              setPartition(null);
              setParams(v ? { topic: v } : {});
            }}
            data={(topics.data?.topics ?? []).map((t) => t.name)}
          />
          <Select
            label="파티션"
            w={110}
            clearable
            placeholder="전체"
            value={partition}
            onChange={setPartition}
            data={Array.from({ length: tinfo?.partitions ?? 0 }, (_, i) => String(i))}
          />
          <NumberInput label="시작 오프셋" w={130} placeholder="끝에서" value={offset} onChange={setOffset} min={0} disabled={live} />
          <NumberInput label="건수" w={90} value={limit} onChange={setLimit} min={1} max={500} disabled={live} />
          <TextInput label="key 필터" w={180} value={key} onChange={(e) => setKey(e.currentTarget.value)} />
          <Select label="디코드" w={120} value={decode} onChange={setDecode} data={['auto', 'sparkplug', 'json', 'raw']} />
          <Button onClick={() => q.refetch()} disabled={!topic || live} variant="light">조회</Button>
          <Switch label="실시간 tail" checked={live} onChange={(e) => setLive(e.currentTarget.checked)} disabled={!topic} />
          {live && (
            <>
              <Badge color={sse.connected ? 'green' : 'gray'}>{sse.connected ? '연결됨' : '연결 중'}</Badge>
              <Button size="xs" variant="default" onClick={() => sse.setPaused(!sse.paused)}>{sse.paused ? '재개' : '일시정지'}</Button>
              <Button size="xs" variant="default" onClick={sse.clear}>비우기</Button>
            </>
          )}
        </Group>
      </Paper>
      {!topic && <Text c="dimmed">토픽을 선택하세요.</Text>}
      {q.error && <Text c="red">{String(q.error)}</Text>}
      {topic && (
        <Paper withBorder radius="md">
          <Table striped highlightOnHover fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>시각</Table.Th>
                <Table.Th>P</Table.Th>
                <Table.Th>오프셋</Table.Th>
                <Table.Th>key</Table.Th>
                <Table.Th>msgType</Table.Th>
                <Table.Th>값</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {rows.map((m) => (
                <Table.Tr key={`${m.partition}-${m.offset}`} style={{ cursor: 'pointer' }} onClick={() => setSel(m)}>
                  <Table.Td style={{ whiteSpace: 'nowrap' }}>{fmtTs(m.timestamp)}</Table.Td>
                  <Table.Td>{m.partition}</Table.Td>
                  <Table.Td>{m.offset}</Table.Td>
                  <Table.Td><Text ff="monospace" size="xs">{m.key}</Text></Table.Td>
                  <Table.Td>{m.headers.msgType ?? m.headers.dlqReason ?? ''}</Table.Td>
                  <Table.Td><Text size="xs" lineClamp={1}>{summary(m)}</Text></Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
          {rows.length === 0 && <Text c="dimmed" p="md" size="sm">레코드 없음</Text>}
        </Paper>
      )}
      <Drawer opened={!!sel} onClose={() => setSel(null)} position="right" size="xl" title="레코드 상세">
        {sel && <MessageDetail m={sel} />}
      </Drawer>
    </>
  );
}

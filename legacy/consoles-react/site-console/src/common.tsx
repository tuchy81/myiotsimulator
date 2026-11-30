import { Badge, Group, Paper, Table, Text, Title } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { fmtTs, useSse } from '@myiot/ui';
import type { ReactNode } from 'react';
import type { SiteEvent } from './types';

export function notifyOk(message: string) {
  notifications.show({ color: 'green', message });
}

export function notifyErr(e: unknown) {
  notifications.show({ color: 'red', title: '실패', message: e instanceof Error ? e.message : String(e) });
}

export function Section({ title, right, children }: { title: string; right?: ReactNode; children: ReactNode }) {
  return (
    <Paper withBorder p="md" radius="md">
      <Group justify="space-between" mb="sm">
        <Title order={5}>{title}</Title>
        {right}
      </Group>
      {children}
    </Paper>
  );
}

export function OnOff({ on, onLabel = '연결됨', offLabel = '끊김' }: { on: boolean | null | undefined; onLabel?: string; offLabel?: string }) {
  if (on === null || on === undefined) return <Badge color="gray" variant="light">알 수 없음</Badge>;
  return (
    <Badge color={on ? 'green' : 'red'} variant="light">
      {on ? onLabel : offLabel}
    </Badge>
  );
}

const EVENT_COLOR: Record<string, string> = {
  SEQ_GAP: 'orange',
  REBIRTH: 'yellow',
  STATE: 'blue',
  NBIRTH: 'green',
  NDEATH: 'red',
  AUTHZ_DENY: 'red',
  KAFKA_ERROR: 'red',
  QUEUE_FULL: 'red',
  CLIENT_CONNECTED: 'teal',
  CLIENT_DISCONNECTED: 'gray',
  MQTT_DISCONNECTED: 'red',
  BRIDGE_UNREACHABLE: 'red',
  BROKER_UNREACHABLE: 'red',
};

export function EventTable({ events, compact }: { events: SiteEvent[]; compact?: boolean }) {
  if (!events.length) return <Text c="dimmed" size="sm">이벤트 없음</Text>;
  return (
    <Table fz="xs" striped>
      <Table.Thead>
        <Table.Tr>
          <Table.Th w={170}>시각</Table.Th>
          {!compact && <Table.Th w={90}>출처</Table.Th>}
          <Table.Th w={170}>유형</Table.Th>
          <Table.Th w={130}>엣지</Table.Th>
          <Table.Th>내용</Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {events.map((e) => (
          <Table.Tr key={`${e.source}-${e.id}`}>
            <Table.Td>{fmtTs(e.ts)}</Table.Td>
            {!compact && <Table.Td>{e.source}</Table.Td>}
            <Table.Td>
              <Badge size="xs" variant="light" color={EVENT_COLOR[e.type] ?? 'gray'}>
                {e.type}
              </Badge>
            </Table.Td>
            <Table.Td>{e.edgeNodeId ?? '-'}</Table.Td>
            <Table.Td>{e.message}</Table.Td>
          </Table.Tr>
        ))}
      </Table.Tbody>
    </Table>
  );
}

/** 초기 목록 + SSE 실시간 이벤트를 합친다. */
export function useLiveEvents(initial: SiteEvent[] | undefined, max = 50) {
  const live = useSse<SiteEvent>('/api/site/events', max);
  const seen = new Set<string>();
  const merged = [...live.items, ...(initial ?? [])].filter((e) => {
    const k = `${e.source}-${e.id}-${e.ts}`;
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  });
  merged.sort((a, b) => b.ts - a.ts);
  return { events: merged.slice(0, max), connected: live.connected };
}

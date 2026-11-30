import { Badge, Button, Code, Group, Modal, Paper, ScrollArea, Stack, Table, Text, Title, type ButtonProps } from '@mantine/core';
import { useDisclosure } from '@mantine/hooks';
import { useState, type ReactNode } from 'react';

const STATUS_COLOR: Record<string, string> = {
  ONLINE: 'green',
  ACTIVE: 'green',
  CONNECTED: 'green',
  VERIFIED: 'green',
  GOOD: 'green',
  REGISTERED: 'blue',
  EXECUTED: 'teal',
  RECEIVED: 'cyan',
  SENT: 'blue',
  CREATED: 'gray',
  OFFLINE: 'red',
  DISCONNECTED: 'red',
  REJECTED: 'red',
  REJECTED_HUB: 'red',
  BAD: 'red',
  NO_ACK: 'orange',
  TIMEOUT: 'orange',
  EXPIRED: 'orange',
  STALE: 'orange',
  BUFFERING: 'orange',
  REPLAYING: 'yellow',
  UNCERTAIN: 'yellow',
  DISCOVERED: 'gray',
  RETIRED: 'gray',
};

/** 상태 배지 (00 공통 UI 규칙: ONLINE 녹색, OFFLINE 빨강, STALE·버퍼링 주황, DISCOVERED 회색). */
export function StatusBadge({ status, label }: { status?: string | null; label?: string }) {
  if (!status) return <Text c="dimmed">-</Text>;
  return (
    <Badge color={STATUS_COLOR[status] ?? 'gray'} variant="light">
      {label ?? status}
    </Badge>
  );
}

export function fmtTs(ms?: number | null) {
  if (!ms) return '-';
  const d = new Date(ms);
  const p = (n: number, w = 2) => String(n).padStart(w, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}.${p(d.getMilliseconds(), 3)}`;
}

export function fmtAgo(ms?: number | null) {
  if (!ms) return '-';
  const s = Math.max(0, Math.round((Date.now() - ms) / 1000));
  if (s < 60) return `${s}초 전`;
  if (s < 3600) return `${Math.floor(s / 60)}분 전`;
  if (s < 86400) return `${Math.floor(s / 3600)}시간 전`;
  return `${Math.floor(s / 86400)}일 전`;
}

export function fmtBytes(n?: number | null) {
  if (n === undefined || n === null) return '-';
  const u = ['B', 'KB', 'MB', 'GB', 'TB'];
  let i = 0;
  let v = n;
  while (v >= 1024 && i < u.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(i === 0 ? 0 : 1)} ${u[i]}`;
}

export function PageHeader({ title, code, children }: { title: string; code?: string; children?: ReactNode }) {
  return (
    <Group justify="space-between" mb="md" wrap="wrap">
      <Group gap="xs">
        {code && <Text c="dimmed" size="sm">{code}</Text>}
        <Title order={3}>{title}</Title>
      </Group>
      <Group gap="xs">{children}</Group>
    </Group>
  );
}

export function StatCard({ label, value, sub, color }: { label: string; value: ReactNode; sub?: ReactNode; color?: string }) {
  return (
    <Paper withBorder p="md" radius="md">
      <Text size="xs" c="dimmed">
        {label}
      </Text>
      <Text fw={700} size="xl" c={color}>
        {value}
      </Text>
      {sub && (
        <Text size="xs" c="dimmed">
          {sub}
        </Text>
      )}
    </Paper>
  );
}

export function JsonView({ value, maxHeight = 400 }: { value: unknown; maxHeight?: number }) {
  return (
    <ScrollArea.Autosize mah={maxHeight}>
      <Code block>{typeof value === 'string' ? value : JSON.stringify(value, null, 2)}</Code>
    </ScrollArea.Autosize>
  );
}

/** 디코드된 Sparkplug 메트릭. 백엔드는 이 형태로 내려준다. */
export interface DecodedMetric {
  name?: string | null;
  alias?: number | null;
  timestamp?: number | null;
  datatype?: string | null;
  value?: unknown;
  quality?: string | null;
  engUnit?: string | null;
  isHistorical?: boolean;
}

export interface DecodedSparkplug {
  timestamp?: number | null;
  seq?: number | null;
  metrics: DecodedMetric[];
}

export function SparkplugView({ payload }: { payload: DecodedSparkplug }) {
  return (
    <Stack gap="xs">
      <Text size="sm">
        seq <b>{payload.seq ?? '-'}</b> · timestamp {fmtTs(payload.timestamp)} · 메트릭 {payload.metrics.length}개
      </Text>
      <Table striped withTableBorder fz="xs">
        <Table.Thead>
          <Table.Tr>
            <Table.Th>이름</Table.Th>
            <Table.Th>alias</Table.Th>
            <Table.Th>값</Table.Th>
            <Table.Th>타입</Table.Th>
            <Table.Th>품질</Table.Th>
            <Table.Th>이력</Table.Th>
            <Table.Th>시각</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {payload.metrics.map((m, i) => (
            <Table.Tr key={i}>
              <Table.Td>{m.name ?? <Text c="dimmed" size="xs">(alias)</Text>}</Table.Td>
              <Table.Td>{m.alias ?? '-'}</Table.Td>
              <Table.Td>
                {String(m.value)} {m.engUnit ?? ''}
              </Table.Td>
              <Table.Td>{m.datatype ?? '-'}</Table.Td>
              <Table.Td>{m.quality ? <StatusBadge status={m.quality} /> : '-'}</Table.Td>
              <Table.Td>{m.isHistorical ? <Badge color="yellow" variant="light">historical</Badge> : ''}</Table.Td>
              <Table.Td>{fmtTs(m.timestamp)}</Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
    </Stack>
  );
}

/** 위험 동작용 확인 버튼 (00 공통 UI 규칙). */
export function ConfirmButton({
  confirmTitle,
  confirmText,
  onConfirm,
  children,
  ...props
}: ButtonProps & {
  confirmTitle: string;
  confirmText: ReactNode;
  onConfirm: () => Promise<unknown> | void;
  children: ReactNode;
}) {
  const [opened, { open, close }] = useDisclosure(false);
  const [busy, setBusy] = useState(false);
  return (
    <>
      <Button {...props} onClick={open}>
        {children}
      </Button>
      <Modal opened={opened} onClose={close} title={confirmTitle} centered>
        <Stack>
          <Text size="sm">{confirmText}</Text>
          <Group justify="flex-end">
            <Button variant="default" onClick={close}>
              취소
            </Button>
            <Button
              color={props.color ?? 'red'}
              loading={busy}
              onClick={async () => {
                setBusy(true);
                try {
                  await onConfirm();
                  close();
                } finally {
                  setBusy(false);
                }
              }}
            >
              확인
            </Button>
          </Group>
        </Stack>
      </Modal>
    </>
  );
}

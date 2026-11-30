import { Badge, Stack, Table, Text, Title } from '@mantine/core';
import { fmtTs, JsonView, SparkplugView, type DecodedSparkplug } from '@myiot/ui';
import type { KafkaMessage } from '../types';

/** 레코드 상세: 헤더 + 디코드 뷰 (Sparkplug / JSON / JWS / 원문). */
export function MessageDetail({ m }: { m: KafkaMessage }) {
  return (
    <Stack gap="sm">
      <Text size="sm">
        <b>{m.topic}</b> · 파티션 {m.partition} · 오프셋 {m.offset} · {fmtTs(m.timestamp)} · {m.size} B
      </Text>
      <Text size="sm">key: <Text span ff="monospace">{m.key ?? '(null)'}</Text></Text>
      <Title order={6}>헤더</Title>
      <Table fz="xs" withTableBorder>
        <Table.Tbody>
          {Object.entries(m.headers).map(([k, v]) => (
            <Table.Tr key={k}>
              <Table.Td w={160}><Text ff="monospace" size="xs">{k}</Text></Table.Td>
              <Table.Td><Text ff="monospace" size="xs">{v}</Text></Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
      <Title order={6}>
        값 <Badge size="sm" variant="light">{m.format}</Badge>
      </Title>
      {m.format === 'sparkplug' ? (
        <SparkplugView payload={m.value as DecodedSparkplug} />
      ) : m.format === 'jws' ? (
        <>
          <Text size="xs" c="dimmed">서명 검증 없이 헤더·클레임만 디코드했습니다.</Text>
          <JsonView value={m.value} />
        </>
      ) : (
        <JsonView value={m.value ?? ''} />
      )}
    </Stack>
  );
}

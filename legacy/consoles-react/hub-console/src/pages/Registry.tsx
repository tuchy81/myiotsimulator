import { Anchor, Button, Group, Modal, Paper, SimpleGrid, Stack, Table, Tabs, Text, TextInput, Title } from '@mantine/core';
import { useDisclosure } from '@mantine/hooks';
import { useQuery } from '@tanstack/react-query';
import { api, ConfirmButton, download, fmtTs, JsonView, PageHeader, StatusBadge, useHasRole } from '@myiot/ui';
import { useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { useSite } from '../site';
import type { Device, Edge, EdgeDetail, IssuedCert, Site, TopicResult } from '../types';
import { isoToMs, notifyError, notifyOk } from '../util';

type CertKind = 'EDGE' | 'BRIDGE' | 'SITE_ADMIN' | 'BROKER_SERVER';

async function issueCert(kind: CertKind, siteCode: string, edgeNodeId?: string) {
  const name = kind === 'EDGE' ? edgeNodeId : kind === 'BRIDGE' ? `bridge-${siteCode}` : kind === 'SITE_ADMIN' ? `site-admin-${siteCode}` : siteCode;
  await download('POST', '/api/registry/certs', `${name}-${kind.toLowerCase().replace('_', '-')}.zip`, { kind, siteCode, edgeNodeId });
  notifyOk(`${kind} 인증서 번들을 내려받았습니다. 개인키는 서버에 저장되지 않습니다.`);
}

// ---------- 사이트 목록 ----------

export function RegistryPage() {
  const { site } = useSite();
  const admin = useHasRole('ADMIN');
  const [opened, { open, close }] = useDisclosure(false);
  const [form, setForm] = useState({ siteCode: '', name: '', brokerEndpoint: 'mqtts://mqtt.xxx.local:8883' });
  const q = useQuery({ queryKey: ['sites-full'], queryFn: () => api.get<Site[]>('/api/registry/sites') });
  const edges = useQuery({ queryKey: ['edges', site], queryFn: () => api.get<Edge[]>(`/api/registry/edges${site ? `?site=${site}` : ''}`) });

  const create = async () => {
    try {
      const r = await api.post<Site & { provisioning: TopicResult[] }>('/api/registry/sites', form);
      notifyOk(`사이트 ${r.site_code} 등록: ${r.provisioning.map((p) => `${p.topic} ${p.status}`).join(', ')}`);
      close();
      q.refetch();
    } catch (e) {
      notifyError(e);
    }
  };

  return (
    <>
      <PageHeader title="사이트·엣지 레지스트리" code="H5">
        {admin && <Button size="xs" onClick={open}>사이트 등록</Button>}
      </PageHeader>
      <Paper withBorder radius="md" mb="md">
        <Table striped highlightOnHover fz="sm">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>사이트 코드</Table.Th>
              <Table.Th>이름</Table.Th>
              <Table.Th>브로커</Table.Th>
              <Table.Th>엣지</Table.Th>
              <Table.Th>토픽 프로비저닝</Table.Th>
              <Table.Th>상태</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {(q.data ?? []).map((s) => (
              <Table.Tr key={s.site_code}>
                <Table.Td><Anchor component={Link} to={`/registry/sites/${s.site_code}`}>{s.site_code}</Anchor></Table.Td>
                <Table.Td>{s.name}</Table.Td>
                <Table.Td><Text ff="monospace" size="xs">{s.broker_endpoint}</Text></Table.Td>
                <Table.Td>{s.edge_count}</Table.Td>
                <Table.Td>{s.topics_provisioned_at ? fmtTs(isoToMs(s.topics_provisioned_at)) : <StatusBadge status="STALE" label="미완료" />}</Table.Td>
                <Table.Td><StatusBadge status={s.status} /></Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </Paper>
      <Title order={5} mb="xs">엣지 {site ? `(${site})` : '(전체)'}</Title>
      <EdgeTable edges={edges.data ?? []} />
      <Modal opened={opened} onClose={close} title="사이트 등록">
        <Stack>
          <TextInput label="사이트 코드 (= group_id)" description="^[A-Z0-9-]{1,32}$" value={form.siteCode} onChange={(e) => setForm({ ...form, siteCode: e.currentTarget.value.toUpperCase() })} />
          <TextInput label="이름" value={form.name} onChange={(e) => setForm({ ...form, name: e.currentTarget.value })} />
          <TextInput label="브로커 엔드포인트" value={form.brokerEndpoint} onChange={(e) => setForm({ ...form, brokerEndpoint: e.currentTarget.value })} />
          <Text size="xs" c="dimmed">등록하면 사이트 토픽 4종(raw, cmd.request, std, dlq)을 만듭니다.</Text>
          <Button onClick={create}>등록</Button>
        </Stack>
      </Modal>
    </>
  );
}

function EdgeTable({ edges }: { edges: Edge[] }) {
  return (
    <Paper withBorder radius="md">
      <Table striped highlightOnHover fz="sm">
        <Table.Thead>
          <Table.Tr>
            <Table.Th>엣지</Table.Th>
            <Table.Th>사이트</Table.Th>
            <Table.Th>설명</Table.Th>
            <Table.Th>장치</Table.Th>
            <Table.Th>인증서 만료</Table.Th>
            <Table.Th>상태</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {edges.map((e) => (
            <Table.Tr key={e.edge_node_id}>
              <Table.Td><Anchor component={Link} to={`/registry/edges/${e.edge_node_id}`}>{e.edge_node_id}</Anchor></Table.Td>
              <Table.Td>{e.site_code}</Table.Td>
              <Table.Td>{e.description}</Table.Td>
              <Table.Td>{e.device_count}</Table.Td>
              <Table.Td>{e.cert_not_after ? fmtTs(isoToMs(e.cert_not_after)).slice(0, 10) : '-'}</Table.Td>
              <Table.Td><StatusBadge status={e.status} /></Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
      {edges.length === 0 && <Text c="dimmed" p="md" size="sm">등록된 엣지 없음</Text>}
    </Paper>
  );
}

// ---------- 사이트 상세 ----------

export function SiteDetailPage() {
  const { code } = useParams();
  const admin = useHasRole('ADMIN');
  const [opened, { open, close }] = useDisclosure(false);
  const [edgeForm, setEdgeForm] = useState({ edgeNodeId: '', description: '' });
  const [prov, setProv] = useState<TopicResult[] | null>(null);
  const s = useQuery({ queryKey: ['site', code], queryFn: () => api.get<Site>(`/api/registry/sites/${code}`) });
  const edges = useQuery({ queryKey: ['edges', code], queryFn: () => api.get<Edge[]>(`/api/registry/edges?site=${code}`) });
  const certs = useQuery({ queryKey: ['certs', code], queryFn: () => api.get<IssuedCert[]>(`/api/registry/certs?site=${code}`) });

  const createEdge = async () => {
    try {
      await api.post('/api/registry/edges', { ...edgeForm, siteCode: code });
      notifyOk(`엣지 ${edgeForm.edgeNodeId} 등록`);
      close();
      edges.refetch();
    } catch (e) {
      notifyError(e);
    }
  };
  const provision = async () => {
    try {
      setProv(await api.post<TopicResult[]>(`/api/registry/sites/${code}/provision`));
      s.refetch();
    } catch (e) {
      notifyError(e);
    }
  };
  const issue = (kind: CertKind) => async () => {
    try {
      await issueCert(kind, code!);
      certs.refetch();
    } catch (e) {
      notifyError(e);
    }
  };

  return (
    <>
      <PageHeader title={`사이트 ${code}`} code="H5">
        <Anchor component={Link} to="/registry" size="sm">← 목록</Anchor>
      </PageHeader>
      {s.data && (
        <Paper withBorder p="md" radius="md" mb="md">
          <SimpleGrid cols={{ base: 1, sm: 4 }}>
            <div><Text size="xs" c="dimmed">이름</Text><Text>{s.data.name}</Text></div>
            <div><Text size="xs" c="dimmed">브로커</Text><Text ff="monospace" size="sm">{s.data.broker_endpoint}</Text></div>
            <div><Text size="xs" c="dimmed">토픽 프로비저닝</Text><Text size="sm">{fmtTs(isoToMs(s.data.topics_provisioned_at))}</Text></div>
            <div><Text size="xs" c="dimmed">상태</Text><StatusBadge status={s.data.status} /></div>
          </SimpleGrid>
          {admin && (
            <Group mt="md" gap="xs">
              <Button size="xs" variant="light" onClick={provision}>토픽 재프로비저닝</Button>
              <ConfirmButton size="xs" variant="light" color="blue" confirmTitle="브리지 인증서 발급" confirmText={`CN=bridge-${code} 인증서와 키를 새로 만듭니다.`} onConfirm={issue('BRIDGE')}>브리지 인증서</ConfirmButton>
              <ConfirmButton size="xs" variant="light" color="blue" confirmTitle="사이트 콘솔 인증서 발급" confirmText={`CN=site-admin-${code} 인증서와 키를 새로 만듭니다.`} onConfirm={issue('SITE_ADMIN')}>site-admin 인증서</ConfirmButton>
              <ConfirmButton size="xs" variant="light" color="blue" confirmTitle="브로커 서버 인증서 발급" confirmText="브로커 서버 인증서(SAN DNS)를 새로 만듭니다." onConfirm={issue('BROKER_SERVER')}>브로커 서버 인증서</ConfirmButton>
            </Group>
          )}
          {prov && (
            <Table fz="xs" mt="sm">
              <Table.Tbody>
                {prov.map((p) => (
                  <Table.Tr key={p.topic}>
                    <Table.Td>{p.topic}</Table.Td>
                    <Table.Td><StatusBadge status={p.status === 'FAILED' || p.status === 'MISMATCH' ? 'OFFLINE' : 'ONLINE'} label={p.status} /></Table.Td>
                    <Table.Td>{p.detail}</Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          )}
        </Paper>
      )}
      <Tabs defaultValue="edges">
        <Tabs.List mb="sm">
          <Tabs.Tab value="edges">엣지</Tabs.Tab>
          <Tabs.Tab value="certs">발급 인증서</Tabs.Tab>
        </Tabs.List>
        <Tabs.Panel value="edges">
          {admin && <Button size="xs" mb="xs" onClick={open}>엣지 등록</Button>}
          <EdgeTable edges={edges.data ?? []} />
        </Tabs.Panel>
        <Tabs.Panel value="certs">
          <CertTable certs={certs.data ?? []} onChange={() => certs.refetch()} />
        </Tabs.Panel>
      </Tabs>
      <Modal opened={opened} onClose={close} title={`엣지 등록 (${code})`}>
        <Stack>
          <TextInput label="edge_node_id" description="^[A-Z0-9-]{1,32}$" value={edgeForm.edgeNodeId} onChange={(e) => setEdgeForm({ ...edgeForm, edgeNodeId: e.currentTarget.value.toUpperCase() })} />
          <TextInput label="설명" value={edgeForm.description} onChange={(e) => setEdgeForm({ ...edgeForm, description: e.currentTarget.value })} />
          <Button onClick={createEdge}>등록</Button>
        </Stack>
      </Modal>
    </>
  );
}

function CertTable({ certs, onChange }: { certs: IssuedCert[]; onChange: () => void }) {
  const admin = useHasRole('ADMIN');
  return (
    <Paper withBorder radius="md">
      <Table striped fz="xs">
        <Table.Thead>
          <Table.Tr>
            <Table.Th>종류</Table.Th>
            <Table.Th>CN</Table.Th>
            <Table.Th>SAN</Table.Th>
            <Table.Th>시리얼</Table.Th>
            <Table.Th>만료</Table.Th>
            <Table.Th>발급자</Table.Th>
            <Table.Th />
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {certs.map((c) => (
            <Table.Tr key={c.serial}>
              <Table.Td>{c.kind}</Table.Td>
              <Table.Td>{c.subject_cn}</Table.Td>
              <Table.Td><Text ff="monospace" size="xs">{c.san_uri}</Text></Table.Td>
              <Table.Td><Text ff="monospace" size="xs">{c.serial.slice(0, 12)}…</Text></Table.Td>
              <Table.Td>{fmtTs(isoToMs(c.not_after)).slice(0, 10)}</Table.Td>
              <Table.Td>{c.issued_by}</Table.Td>
              <Table.Td>
                {c.revoked_at ? (
                  <StatusBadge status="RETIRED" label="폐기됨" />
                ) : (
                  admin && (
                    <ConfirmButton size="compact-xs" variant="subtle" confirmTitle="인증서 폐기 표시" confirmText="MVP는 CRL/OCSP가 없어 폐기 표시만 합니다. 사이트 콘솔에서 해당 클라이언트를 강제 종료하세요."
                      onConfirm={async () => { await api.post(`/api/registry/certs/${c.serial}/revoke`); onChange(); }}>폐기</ConfirmButton>
                  )
                )}
              </Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
      {certs.length === 0 && <Text c="dimmed" p="md" size="sm">허브에서 발급한 인증서 없음 (dev-ca.sh로 만든 최초 인증서는 여기 나오지 않습니다)</Text>}
    </Paper>
  );
}

// ---------- 엣지 상세 ----------

export function EdgeDetailPage() {
  const { id } = useParams();
  const admin = useHasRole('ADMIN');
  const [opened, { open, close }] = useDisclosure(false);
  const [dev, setDev] = useState({ deviceId: '', protocol: 'modbus-tcp', description: '' });
  const q = useQuery({ queryKey: ['edge', id], queryFn: () => api.get<EdgeDetail>(`/api/registry/edges/${id}`), refetchInterval: 15_000 });
  const e = q.data;
  const act = (fn: () => Promise<unknown>, ok: string) => async () => {
    try {
      await fn();
      notifyOk(ok);
      q.refetch();
    } catch (err) {
      notifyError(err);
    }
  };

  return (
    <>
      <PageHeader title={`엣지 ${id}`} code="H5">
        {e && <Anchor component={Link} to={`/registry/sites/${e.site_code}`} size="sm">← 사이트 {e.site_code}</Anchor>}
      </PageHeader>
      {e && (
        <>
          <Paper withBorder p="md" radius="md" mb="md">
            <SimpleGrid cols={{ base: 1, sm: 4 }}>
              <div><Text size="xs" c="dimmed">사이트</Text><Text>{e.site_code}</Text></div>
              <div><Text size="xs" c="dimmed">상태</Text><StatusBadge status={e.status} /></div>
              <div><Text size="xs" c="dimmed">인증서</Text><Text size="sm">{e.cert_serial ? `${e.cert_serial.slice(0, 12)}… / ${fmtTs(isoToMs(e.cert_not_after)).slice(0, 10)}` : '허브 발급 이력 없음'}</Text></div>
              <div><Text size="xs" c="dimmed">SAN URI</Text><Text ff="monospace" size="xs">urn:iiot:{e.site_code}:{e.edge_node_id}</Text></div>
            </SimpleGrid>
            {admin && e.status !== 'RETIRED' && (
              <Group mt="md" gap="xs">
                <ConfirmButton size="xs" color="blue" confirmTitle="엣지 인증서 번들 발급"
                  confirmText={`CN=${e.edge_node_id}, SAN=urn:iiot:${e.site_code}:${e.edge_node_id} 인증서·키·.env를 ZIP으로 내려받습니다.`}
                  onConfirm={act(() => issueCert('EDGE', e.site_code, e.edge_node_id), '발급 완료')}>인증서 번들 발급</ConfirmButton>
                <Button size="xs" variant="light" onClick={open}>장치 등록</Button>
                <ConfirmButton size="xs" variant="light" confirmTitle="엣지 폐기" confirmText="엣지를 RETIRED로 바꿉니다. 이후 인증서를 발급할 수 없습니다."
                  onConfirm={act(() => api.post(`/api/registry/edges/${id}/retire`), '폐기됨')}>엣지 폐기</ConfirmButton>
              </Group>
            )}
          </Paper>
          <Title order={5} mb="xs">장치</Title>
          <Paper withBorder radius="md" mb="md">
            <Table striped fz="sm">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>장치</Table.Th>
                  <Table.Th>프로토콜</Table.Th>
                  <Table.Th>설명</Table.Th>
                  <Table.Th>첫 발견</Table.Th>
                  <Table.Th>마지막 BIRTH</Table.Th>
                  <Table.Th>상태</Table.Th>
                  <Table.Th />
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {e.devices.map((d: Device) => (
                  <Table.Tr key={d.device_id}>
                    <Table.Td>{d.device_id}</Table.Td>
                    <Table.Td>{d.protocol}</Table.Td>
                    <Table.Td>{d.description}</Table.Td>
                    <Table.Td>{fmtTs(isoToMs(d.first_seen))}</Table.Td>
                    <Table.Td>{fmtTs(isoToMs(d.last_birth))}</Table.Td>
                    <Table.Td><StatusBadge status={d.status} /></Table.Td>
                    <Table.Td>
                      {admin && d.status === 'DISCOVERED' && (
                        <Button size="compact-xs" onClick={act(() => api.post(`/api/registry/devices/${id}/${d.device_id}/approve`), `${d.device_id} 승인`)}>승인</Button>
                      )}
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Paper>
          <Title order={5} mb="xs">마지막 BIRTH 메트릭 정의</Title>
          {e.births.length === 0 && <Text c="dimmed" size="sm">BIRTH 수신 이력 없음</Text>}
          {e.births.map((b) => (
            <Paper withBorder p="sm" radius="md" mb="sm" key={b.device_id || '(node)'}>
              <Text size="sm" fw={600} mb={4}>{b.device_id || 'NBIRTH (노드)'} · {fmtTs(b.birth_ts)}</Text>
              <JsonView value={JSON.parse(b.metrics)} maxHeight={240} />
            </Paper>
          ))}
        </>
      )}
      <Modal opened={opened} onClose={close} title="장치 등록">
        <Stack>
          <TextInput label="device_id" value={dev.deviceId} onChange={(ev) => setDev({ ...dev, deviceId: ev.currentTarget.value.toUpperCase() })} />
          <TextInput label="프로토콜" value={dev.protocol} onChange={(ev) => setDev({ ...dev, protocol: ev.currentTarget.value })} />
          <TextInput label="설명" value={dev.description} onChange={(ev) => setDev({ ...dev, description: ev.currentTarget.value })} />
          <Button onClick={act(async () => { await api.post(`/api/registry/edges/${id}/devices`, dev); close(); }, '장치 등록')}>등록</Button>
        </Stack>
      </Modal>
    </>
  );
}

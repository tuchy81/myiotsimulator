import type { DecodedSparkplug } from '@myiot/ui';

export interface Site {
  site_code: string;
  name: string | null;
  broker_endpoint: string;
  status: string;
  topics_provisioned_at: string | null;
  created_at: string;
  edge_count?: number;
}

export interface Edge {
  edge_node_id: string;
  site_code: string;
  description: string | null;
  status: string;
  cert_serial: string | null;
  cert_not_after: string | null;
  device_count?: number;
}

export interface Device {
  edge_node_id: string;
  device_id: string;
  site_code?: string;
  protocol: string | null;
  description: string | null;
  status: string;
  first_seen: string | null;
  last_birth: string | null;
}

export interface Birth {
  device_id: string;
  metrics: string;
  birth_ts: number | null;
  updated_at: string;
}

export interface EdgeDetail extends Edge {
  devices: Device[];
  births: Birth[];
}

export interface IssuedCert {
  serial: string;
  subject_cn: string;
  san_uri: string;
  kind: string;
  site_code: string;
  not_before: string;
  not_after: string;
  revoked_at: string | null;
  issued_by: string | null;
}

export interface TopicResult {
  topic: string;
  status: string;
  detail: string;
}

export interface Asset {
  asset_id: string;
  display_name: string;
  site: string | null;
  area: string | null;
  line: string | null;
  slug: string | null;
  active_bindings?: number;
}

export interface StdMetric {
  metric_id: string;
  uns_name: string | null;
  data_type: string;
  unit: string | null;
  kind: string;
}

export interface Binding {
  id: number;
  edge_node_id: string;
  device_id: string;
  source_metric: string;
  asset_id: string;
  metric_id: string;
  value_scale: number;
  value_offset: number;
  valid_from: string;
  valid_to: string | null;
}

export interface Unmapped {
  site: string;
  edgeNodeId: string;
  deviceId: string;
  sourceMetric: string;
  count: number;
  firstSeen: number;
  lastSeen: number;
  lastValue: unknown;
  unit: string | null;
}

export interface DeviceState {
  kind: 'EDGE' | 'DEVICE';
  site: string;
  edgeNodeId: string;
  deviceId: string | null;
  state: string;
  reason: string;
  bdSeq: number | null;
  buffering: boolean;
  since: number;
  lastSeen: number;
  health: Record<string, unknown> | null;
}

export interface StdRecord {
  asset_id: string;
  metric_id: string;
  ts_ms: number;
  value: unknown;
  quality: string;
  unit: string | null;
  is_historical: boolean;
  site: string;
  edge_node_id: string;
  device_id: string;
  source_metric: string;
}

export interface TopicInfo {
  name: string;
  partitions: number;
  replicationFactor: number;
  retentionMs: number | null;
  cleanupPolicy: string | null;
  endOffsetSum: number;
  messages: number;
  sizeBytes: number;
  ratePerMin: number | null;
}

export interface KafkaMessage {
  topic: string;
  partition: number;
  offset: number;
  timestamp: number;
  key: string | null;
  headers: Record<string, string | null>;
  size: number;
  format: 'sparkplug' | 'json' | 'jws' | 'text' | 'base64' | 'tombstone' | 'error';
  value?: unknown;
}

export type SparkplugValue = DecodedSparkplug;

export interface GroupInfo {
  groupId: string;
  state: string;
  members: number;
  memberList: { clientId: string; host: string; partitions: number }[];
  topics: string[];
  totalLag: number;
  partitions?: { topic: string; partition: number; committed: number; endOffset: number; lag: number; owner: string | null }[];
}

export interface Command {
  command_id: string;
  site: string | null;
  edge_node_id: string | null;
  device_id: string | null;
  tag: string | null;
  asset_id: string | null;
  metric_id: string | null;
  action: string;
  value_json: string | null;
  ttl_sec: number;
  status: string;
  reason_code: string | null;
  reason?: string | null;
  requested_by: string;
  created_at: string;
  sent_at: string | null;
  updated_at: string;
  jws?: string | null;
  jwsDecoded?: { header?: unknown; claims?: unknown };
  stages?: { stage: string; reason_code: string | null; readback_value: string | null; edge_ts: number | null; plc_ts: number | null; received_at: string }[];
}

export interface WritePolicy {
  asset_id: string;
  metric_id: string;
  min_value: number | null;
  max_value: number | null;
  enabled: boolean;
}

export interface KillSwitch {
  scope: string;
  enabled: boolean;
  updated_by: string | null;
  updated_at: string;
}

export interface SeriesPoint {
  ts: number;
  count: number;
}

export interface Overview {
  kafka: { ok: boolean; brokers?: { id: number; host: string }[]; controller?: number; partitions?: number; underReplicatedPartitions?: number; error?: string };
  sites: { site: string; rawPerMin: number; stdPerMin: number; dlqPerMin: number; stdSeries: SeriesPoint[]; dlqSeries: SeriesPoint[] }[];
  edges: { online: number; offline: number; buffering: number; devicesOnline: number; devicesStale: number; devicesOffline: number };
  dlqRatio: number;
  commands: { byStatus: Record<string, number>; total: number; successRate: number };
  alerts: { ts: number; level: string; source: string; message: string }[];
}

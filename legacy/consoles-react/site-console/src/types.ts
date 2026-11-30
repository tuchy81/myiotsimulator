export interface SiteEvent {
  id: number;
  ts: number;
  source: string;
  type: string;
  edgeNodeId?: string | null;
  message: string;
}

export interface BridgeStatus {
  reachable: boolean;
  error?: string;
  site?: string;
  hostId?: string;
  phase?: string;
  leader?: boolean;
  mqttConnected?: boolean;
  mqttUrl?: string;
  mqttConnectedAt?: number | null;
  kafkaHealthy?: boolean;
  kafkaBootstrap?: string;
  kafkaLastError?: string | null;
  state?: { online: boolean | null; timestamp: number; publishedAt: number | null };
  internalQueue?: { size: number; max: number; backpressure: boolean; dropped: number; sentRecords: number };
  startedAt?: number;
}

export interface Point {
  ts: number;
  inRate: number;
  outRate: number;
  droppedRate: number;
  connections: number;
}

export interface Overview {
  site: string;
  broker: {
    reachable: boolean;
    error?: string | null;
    node?: { name: string; status: string; version: string; uptime: number; memoryUsed: string; memoryTotal: string };
    subscriptions?: number;
    retained?: number;
    connections?: Record<string, number>;
    connectionsTotal?: number;
    msgInRate?: number | null;
    msgOutRate?: number | null;
    droppedRate?: number | null;
    totals?: Record<string, number | null>;
  };
  series: Point[];
  primaryHost?: { online: boolean; timestamp: number; receivedAt: number; retained: boolean } | null;
  monitorConnected: boolean;
  bridge: BridgeStatus;
  events: SiteEvent[];
}

export interface EdgeSessionInfo {
  edgeNodeId: string;
  online: boolean;
  birthReceived: boolean;
  bdSeq: number | null;
  lastSeq: number | null;
  deviceCount: number;
  lastMsgTs: number | null;
  birthTs: number | null;
  gapCount: number;
  rebirthCount: number;
  lastRebirthTs: number | null;
  msgPerSec: number;
  msgTotal: number;
}

export interface EdgeRow {
  edgeNodeId: string;
  connected: boolean;
  certCn?: string;
  ip?: string;
  connectedAt?: string;
  subscriptions?: number;
  session: EdgeSessionInfo | null;
}

export interface ClientRow {
  clientid: string;
  type: string;
  certCn: string | null;
  connected: boolean;
  ip: string | null;
  port: number;
  connectedAt: string | null;
  disconnectedAt: string | null;
  keepalive: number;
  protoVer: number;
  cleanStart: boolean;
  expiryInterval: number;
  subscriptions: number;
  inflight: number;
  mqueueLen: number;
  mqueueDropped: number;
  recvMsg: number;
  sendMsg: number;
}

export interface Subscription {
  clientid: string;
  topic: string;
  qos: number;
  type: string;
}

export function isoToMs(s?: string | null) {
  return s ? Date.parse(s) : null;
}

export function fmtUptime(ms?: number) {
  if (!ms) return '-';
  const s = Math.floor(ms / 1000);
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  return d ? `${d}일 ${h}시간` : h ? `${h}시간 ${m}분` : `${m}분 ${s % 60}초`;
}

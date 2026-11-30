// 콘솔 API 계약(스펙 04 §8)의 응답 형태
export type Role = 'viewer' | 'operator' | 'admin'
export interface User { username: string; role: Role }
export type Ts = number | null

export interface Check { name: string; status: string; detail?: string | null }

export interface Alert {
  id: number | string; ts: Ts; lastTs: Ts; severity: string; kind: string; source: string
  message: string; count: number; ackedBy?: string | null; ackedAt?: Ts
}

export interface Overview {
  site: string
  components: { name: string; label: string; status: string; detail?: string; version?: string }[]
  edges: { registered: number; online: number }
  messagesPerSec: number
  state: { online: boolean; timestamp: Ts } | null
  bridge: { role: string; kafkaConnected: boolean; lastProduceLatencyMs: number | null } | null
  alerts: { open: number; recent: Alert[] }
}

export interface EdgeRow {
  edgeNodeId: string; ring: string; org: string; description: string
  status: string; registeredAt: Ts; registeredBy: string
  online: boolean; lastBirthTs: Ts; lastSeenTs: Ts; seqErrors: number; deviceCount: number
  journalState: string | null; certDaysLeft: number | null; certNotAfter: Ts; deployRev: string | null
  configValid: boolean | null; configUpdatedAt: Ts; publishedDigest: string | null; publishedAt: Ts
  tokenStatus: string
}
export interface Token {
  id: number | string; edgeNodeId: string; status: string; createdAt: Ts; createdBy: string
  expiresAt: Ts; usedAt: Ts; revokedAt: Ts
}
export interface Cert {
  serial: string; edgeNodeId: string; subject: string; notBefore: Ts; notAfter: Ts; daysLeft: number
  revokedAt: Ts; revokeReason: string | null; issuedVia: string
}
export interface Publish {
  id: number | string; digest: string; reference: string; signatureTag: string; publishedAt: Ts; publishedBy: string
}
export interface HealthPoint { ts: Ts; metrics: Record<string, number> }
export interface EdgeDetail extends EdgeRow {
  devices: { deviceId: string; online: boolean; lastSeenTs: Ts; birthTs: Ts }[]
  lifecycle: { type: string; deviceId: string | null; ts: Ts; bdSeq: number | null }[]
  health: { ts: Ts; metrics: Record<string, unknown> } | null
  healthTrend: HealthPoint[]
  tokens: Token[]
  publishes: Publish[]
  certs: Cert[]
}
export interface IssuedToken { id: number | string; token: string; expiresAt: Ts }
export interface EdgeConfig {
  yaml: string; valid: boolean; errors: string[]; updatedAt?: Ts; updatedBy?: string | null
  publishedDigest?: string | null; publishedAt?: Ts
}
export interface PublishResult { digest: string; reference: string; signatureTag: string; publishedAt: Ts }

export interface Listener {
  id: string; name: string; bind: string; zone: string; running: boolean; connections: number
  maxConnections: number | string; messagesRate: string; maxConnRate: string; mountpoint: string
}
export interface BrokerMetrics {
  connections: number; sessions: number; receivedMsgRate: number; sentMsgRate: number; droppedMsgRate: number
  bridgeQueueLen: number; bridgeQueueLimit: number; bridgeQueueDropped: number
  authFailures: number; aclDenied: number; rateLimited: number; uptimeSec: number; version: string
}
export interface BrokerClient {
  clientId: string; username: string; listener: string; zone: string; ip: string; connectedAt: Ts
  mqueueLen: number; mqueueDropped: number; subscriptions: number; attrs: { edge?: string; grp?: string } | null
}
export interface AclDenial { ts: Ts; clientId: string; username: string; topic: string; action: string }
export interface BrokerConfig {
  site: string; bridgeQueueLen: number; edgeMessagesRate: string; edgeMaxConnRate: string; extMessagesRate: string
  acl: string; lastAppliedAt: Ts; lastAppliedBy: string | null
}
export interface ApplyResult { status: string; checks: Check[] }

export interface BridgeStatus {
  reachable: boolean; message?: string
  bridgeId?: string; role?: string; phase?: string
  state?: { online: boolean; timestamp: Ts; lastPublishedAt: Ts; reason: string | null }
  mqtt?: { connected: boolean; url: string; connectedAt: Ts }
  kafka?: {
    connected: boolean; bootstrap: string; auth: string; lastError: string | null
    lastProduceLatencyMs: number | null; queueSize: number; dropped: number; produced: number
  }
  rates?: { mqttPerSec: number; kafkaPerSec: number }
  routes?: { key: string; input: string; output: string; total: number; lastMinute: number; failed: number }[]
  downlink?: {
    running: boolean; consumerGroup: string; published: number; droppedForeign: number; errors: number
    lastError: string | null
  }
  edgesOnline?: number; uptimeSec?: number
}
export interface BridgeEvent { id: number | string; ts: Ts; type: string; edgeNodeId: string | null; message: string }

export interface CertEvent {
  id: number | string; ts: Ts; edgeNodeId: string; action: string; result: string; httpStatus: number | null
  reason: string | null; serial: string | null; notAfter: Ts; remoteAddr: string | null
}
export interface CertsView { events: CertEvent[]; certs: Cert[]; expiring: Cert[] }

export interface DeployView {
  registry: { url: string; refHost: string; reachable: boolean; message?: string | null }
  upstream: string
  rings: { tag: string; digest: string | null; version: string | null; signed: boolean }[]
  edgeConfigs: { edgeNodeId: string; digest: string; signed: boolean; publishedAt: Ts }[]
  edges: { edgeNodeId: string; ring: string; deployRev: string | null; configRev: string | null; online: boolean }[]
}

export interface Mapping { path: string; tag: string; type: string; engUnit?: string | null }
export interface ExtSource {
  name: string; username: string; prefix: string; virtualEdge: string; deviceId: string; enabled: boolean
  mapping: Mapping[]; createdAt: Ts
}
export interface ExtStatus {
  reachable: boolean; mqttConnected?: boolean; stateOnline?: boolean; message?: string
  sources?: { name: string; virtualEdge: string; lastMessageTs: Ts; received: number; published: number; spooled: number; errors: number }[]
}

export interface AuditRow {
  id: number | string; ts: Ts; actor: string; role: string; action: string; target: string; detail: string; result: string
}

export interface WizardStep {
  step: string; order: number; title: string; status: string; detail?: string | null; ranAt: Ts; ranBy?: string | null
  checks: Check[]
}
export interface WizardState { steps: WizardStep[]; versions: { component: string; version: string }[] }
export interface KafkaPackage {
  present: boolean
  package?: {
    site?: string; bootstrapServers?: string; principal?: string; auth?: string
    topics?: { write?: string[]; read?: string[] }; contractVer?: string
  } | null
  importedAt?: Ts; importedBy?: string | null
}

export const VALUE_TYPES = ['Boolean', 'Int32', 'Int64', 'Float', 'Double', 'String']

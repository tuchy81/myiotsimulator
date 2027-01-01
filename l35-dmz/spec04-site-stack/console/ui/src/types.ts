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
  // v2.2 등록 대기 (B14 (6)): NONE | PENDING | EXPIRING | USED | EXPIRED | REVOKED
  enrollState?: string; tokenExpiresAt?: Ts; tokenUsedAt?: Ts
  brokerBanned?: boolean
}
export interface Token {
  id: number | string; edgeNodeId: string; status: string; createdAt: Ts; createdBy: string
  expiresAt: Ts; usedAt: Ts; revokedAt: Ts
}
export interface Cert {
  serial: string; edgeNodeId: string; subject: string; notBefore: Ts; notAfter: Ts; daysLeft: number
  revokedAt: Ts; revokeReason: string | null; issuedVia: string
  replacedBy?: string | null; replacedAt?: Ts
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
  codes?: EnrollCodeRow[]
  publishes: Publish[]
  certs: Cert[]
}
export interface IssuedToken { id: number | string; token: string; expiresAt: Ts }
// 검증 오류를 장치·경로별로 나눈 것 (S4-26). scope: devices[X] | drivers[X] | commandLinks[X] | config
export interface ConfigIssue { scope: string; path: string; message: string }
export interface Validation { valid: boolean; errors: string[]; needsMigration?: boolean; issues?: ConfigIssue[] }
export interface EdgeConfig extends Validation {
  yaml: string; updatedAt?: Ts; updatedBy?: string | null
  publishedDigest?: string | null; publishedAt?: Ts; template?: boolean
}
// "2.0으로 변환" 미리보기·저장 (S4-27)
export interface MigrateResult { changed: boolean; yaml: string; problems: string[]; validation: Validation | null; applied: boolean; message?: string }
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
  mqueueLen: number; mqueueDropped: number; subscriptions: number; attrs: { edge?: string; grp?: string; svc?: string } | null
}
export interface AclDenial { ts: Ts; clientId: string; username: string; topic: string; action: string }
export interface BrokerConfig {
  site: string; source?: string; bridgeQueueLen: number; edgeMessagesRate: string; edgeMaxConnRate: string; extMessagesRate: string
  acl: string; lastAppliedAt: Ts; lastAppliedBy: string | null
}
export interface ApplyResult { status: string; checks: Check[] }
// v1.1 (스펙 04 §4.4, §8.2.1)
export interface DriftItem {
  id: string; kind: 'VALUE' | 'EXTRA' | 'MISSING'; area: string; path: string
  expected: string | null; actual: string | null; action: 'REVERT' | 'DELETE' | 'REAPPLY'; note: string | null
}
export interface DriftView {
  source: string; checkedAt: Ts; intervalMs: number; lastScheduledAt: Ts; lastError: string | null
  count: number; items: DriftItem[]; notes: string[]
}
export interface RevertResult {
  reverted: { id: string; path: string; action: string; before: string | null; after: string | null; ok: boolean; message: string | null }[]
  diff: DriftView
}
export interface RetainedMessage {
  topic: string; size: number; storedAt: Ts; qos: number; fromClientId: string | null; contentType: string; content: unknown
}
export interface RetainedView { filters: string[]; messages: RetainedMessage[] }
export interface License {
  version: string | null; edition: string | null; editionLabel: string; licensed: boolean; source: string | null; customer: string | null
  expiryAt: Ts; daysLeft: number | null; maxConnections: number | null; connections: number; usagePct: number | null
  expiryAlarm: boolean; connectionAlarm: boolean
}
export interface PurgeResult {
  clientId: string; connected: boolean; queued: number; inflight: number; discard: number; executed: boolean
  confirmToken?: string; message?: string
  rebirth?: { requested: string[]; skipped: string[]; bridgeReconnected?: boolean; error?: string }
}
// v1.1 메시지 흐름 추적 (스펙 04 §8.2.2): 머리 정보만
export interface TraceEntry {
  ts: Ts; msgType: string; deviceId: string | null; seq: number | null; size: number; isHistorical: boolean | null
  kafka: string; kafkaLatencyMs: number | null
}
export interface TraceView {
  edgeNodeId: string; active: boolean; startedAt: Ts; expiresAt: Ts; ringSize: number; maxEdges: number
  tracing: string[]; count: number; entries: TraceEntry[]
}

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

// v2.2 등록 꾸러미 (B14 (2), 계약 EnrollPack)
export interface EnrollPack {
  v: number; edgeNodeId: string; groupId: string; registry: string; ra: string; raCaSha256: string
  hosts?: Record<string, string>; token: string; expiresAt: number
}
// 등록 코드 (짧은 임시 번호): 엣지에서 iiot-agent enroll --site {site} 에 code 를 넣는다
export interface EnrollCode { id: number | string; edgeNodeId: string; code: string; site: string; command: string; expiresAt: number }
export interface EnrollCodeRow {
  id: number | string; status: string; createdAt: Ts; createdBy?: string | null; expiresAt: Ts; usedAt?: Ts
  redeemCount: number; lastRedeemAt?: Ts; lastRedeemAddr?: string | null
}
export interface EdgeRevokeResult { edgeNodeId: string; revoked: string[]; banned: boolean; kicked: boolean }

// 팩 카탈로그 D11 (B05, B16-8): 수집 드라이버(iiot/edge-driver/*)와 명령 링크(iiot/edge-cmdlink/*)
export type PackKind = 'DRIVER' | 'CMDLINK'
export interface SchemaRow {
  path: string; type: string; required: boolean; allowed: string | null; pattern: string | null
  range: string | null; description: string | null; branch: string | null
}
export interface DriverVersion {
  version: string; digest: string | null; signed: boolean; signedBy: string | null; rings: string[]; usable: boolean; errors: string[]
  hasSchema: boolean; schemaError: string | null
  maker?: string; mode?: string; spiVersion?: string; minHostVer?: string; minCmdVer?: string
  resources?: { cpus?: string; memory?: string } | null; egress?: { proto: string; port: number }[] | null
  review?: { id?: string; reviewers?: number } | null
  manifestYaml?: string | null; schemaJson?: string | null; schemaRows?: SchemaRow[]
}
export interface DriverUse { edgeNodeId: string; version: string | null; ring: string | null; devices: number; needsMigration: boolean; published: boolean }
export interface DriverRow {
  name: string; repo?: string | null; inMirror: boolean; valid: boolean; latest: string | null
  versions: DriverVersion[]; rings: Record<string, string | null>; problems: string[]; edgeCount: number; edges: DriverUse[]
}
export interface PackListBase {
  kind: PackKind; registry: string; repoPrefix: string; reachable: boolean; message: string | null; scannedAt: Ts; keys: string[]
}
export interface DriverList extends PackListBase { drivers: DriverRow[] }
export interface CmdLinkList extends PackListBase { cmdlinks: DriverRow[] }
export interface DriverDetail extends DriverRow { kind: PackKind; reachable: boolean; message: string | null; keys: string[] }

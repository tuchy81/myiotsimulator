// Package paths 는 스펙 02 §3 의 파일 배치를 한곳에 모은다. Root 접두어로 시험에서 바꿀 수 있다.
package paths

import (
	"path/filepath"
	"strings"
)

type Paths struct{ Root string }

func New(root string) Paths {
	if root == "" {
		root = "/"
	}
	return Paths{Root: root}
}

func (p Paths) j(parts ...string) string {
	return filepath.Join(append([]string{p.Root}, parts...)...)
}

func (p Paths) EtcDir() string    { return p.j("etc/iiot") }
func (p Paths) AgentYAML() string { return p.j("etc/iiot/agent.yaml") }

// SiteFile: 사이트 주소 한 줄 (선택). 있으면 enroll 은 등록 코드만 묻는다.
func (p Paths) SiteFile() string  { return p.j("etc/iiot/site") }
func (p Paths) TrustDir() string  { return p.j("etc/iiot/trust") }
func (p Paths) CosignPub() string { return p.j("etc/iiot/trust/cosign.pub") }
func (p Paths) CARoots() string   { return p.j("etc/iiot/trust/ca-roots.pem") }
func (p Paths) CertsDir() string  { return p.j("etc/iiot/certs") }
func (p Paths) EdgeCrt() string   { return p.j("etc/iiot/certs/edge.crt") }
func (p Paths) CACrt() string     { return p.j("etc/iiot/certs/ca.crt") }
func (p Paths) EdgeKey() string   { return p.j("etc/iiot/certs/edge.key") } // --dev 전용
func (p Paths) KeyRef() string    { return p.j("etc/iiot/certs/key.ref") }

func (p Paths) OptDir() string         { return p.j("opt/iiot") }
func (p Paths) ReleasesDir() string    { return p.j("opt/iiot/releases") }
func (p Paths) EdgeConfigsDir() string { return p.j("opt/iiot/edge-config") }
func (p Paths) Current() string        { return p.j("opt/iiot/current") }

// ReleaseDir: /opt/iiot/releases/{digest}
func (p Paths) ReleaseDir(digest string) string { return filepath.Join(p.ReleasesDir(), digest) }

// EdgeConfigFile: /opt/iiot/edge-config/{digest}/edge-config.yaml
func (p Paths) EdgeConfigFile(digest string) string {
	return filepath.Join(p.EdgeConfigsDir(), digest, "edge-config.yaml")
}

func (p Paths) StateDir() string  { return p.j("var/lib/iiot/agent") }
func (p Paths) StateFile() string { return p.j("var/lib/iiot/agent/state.json") }

// LockFile: 데몬 루프와 CLI 가 같이 쓰는 잠금 (INTERFACES §2, B14 (9)).
func (p Paths) LockFile() string    { return p.j("run/iiot/agent.lock") }
func (p Paths) BufferDir() string   { return p.j("var/lib/iiot/buffer") }
func (p Paths) JournalDir() string  { return p.j("var/lib/iiot/buffer") }
func (p Paths) RunDir() string      { return p.j("run/iiot") }
func (p Paths) MetricsFile() string { return p.j("run/iiot/host-metrics.json") }
func (p Paths) TPMDevice() string   { return "/dev/tpmrm0" }

// EdgeStatusFile: C05 가 5초마다 쓰는 수집 상태 파일 (B14 (8), 계약 EdgeStatus.PATH).
func (p Paths) EdgeStatusFile() string { return p.j("run/iiot/status/edge-status.json") }

// AuditLog: 변경 명령 감사 기록 (JSON 한 줄, B14 (3)).
func (p Paths) AuditLog() string { return p.j("var/log/iiot-agent-audit.log") }

// CmdSwitch: 로컬 명령 스위치 (enabled | disabled).
func (p Paths) CmdSwitch() string    { return p.j("etc/iiot/local/cmd-switch") }
func (p Paths) ImageRelease() string { return p.j("etc/iiot/image-release") }
func (p Paths) HostsFile() string    { return p.j("etc/hosts") }

// DriversDir: /opt/iiot/drivers/{name}/{digest hex}/ (B05 (5), INTERFACES §1.3).
func (p Paths) DriversDir() string { return p.j("opt/iiot/drivers") }
func (p Paths) DriverDir(name, digest string) string {
	return filepath.Join(p.DriversDir(), name, strings.TrimPrefix(digest, "sha256:"))
}

// CmdLinksDir: /opt/iiot/cmdlinks/{name}/{digest hex}/ (B16-4, INTERFACES-v2.3 §3, R13).
func (p Paths) CmdLinksDir() string { return p.j("opt/iiot/cmdlinks") }
func (p Paths) CmdLinkDir(name, digest string) string {
	return filepath.Join(p.CmdLinksDir(), name, strings.TrimPrefix(digest, "sha256:"))
}

// LocalbusSecretsDir: 로컬 버스 계정(c03·c04·c05, c01-{name}) 비밀번호 보관소 (0700, 파일 0600).
// 처음 한 번 만들고 계속 같은 값. unenroll --purge 가 지운다 (감사 A-02·B-04).
func (p Paths) LocalbusSecretsDir() string { return p.j("var/lib/iiot/agent/localbus") }

// CmdStateDir: C04(cmd) 상태 디렉터리. unenroll --purge 가 지운다 (감사 B-04).
func (p Paths) CmdStateDir() string { return p.j("var/lib/iiot/cmd") }

// ValidDigest 는 디렉터리 이름으로 쓰기 전에 다이제스트 형식을 확인한다.
func ValidDigest(d string) bool {
	if !strings.HasPrefix(d, "sha256:") || len(d) != 71 {
		return false
	}
	for _, c := range d[7:] {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

package agent

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/myiot/iiot-agent/internal/state"
)

// 명령 링크 팩 시험 (B16-4, INTERFACES-v2.3 §3, S3-38·S3-39).

const devPLC03Cmd = `  - deviceId: PLC-03
    connector: opcua
    endpoint: opc.tcp://10.20.3.13:4840
    tags: [{ tag: weld/current, addr: 'ns=3;s=x', type: Float }]
    command:
      link: opcua
      base: 'ns=3;s="DB20"."Cmd"'
      whitelist: [ { commandCode: 1201, tag: weld/current, min: 0, max: 10 } ]
`

func edgeConfigLinks() string {
	return strings.Replace(edgeConfigDrivers("{name: opcua}", devPLC03Cmd), "profiles: [core]\ndrivers: [{name: opcua}]\n",
		"profiles: [core, cmd]\ndrivers: [{name: opcua}]\ncommandLinks: [{name: opcua}]\n", 1)
}

// runningLinks: 번들 3.0.0 + 드라이버 opcua + 명령 링크 opcua 로 등록까지 끝낸다.
func runningLinks(t *testing.T) (*driverEnv, string) {
	e := &driverEnv{env: newEnv(t)}
	e.driverKey, _ = ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	b := e.pushBundle2("3.0.0", driverTmpl, "")
	e.pushDriver("opcua", driverYAML("opcua", "2.0.0", ""), e.driverKey)
	e.pushCmdLink("opcua", cmdlinkYAML("opcua", "2.0.0", ""), e.driverKey)
	e.pushConfig(edgeConfigLinks(), true)
	e.est.AddToken("tok-l", edge, 0, 0)
	if err := e.enroll("tok-l"); err != nil {
		t.Fatalf("enroll: %v", err)
	}
	return e, b
}

func TestCmdLinkFirstApply(t *testing.T) {
	e, b := runningLinks(t)
	s := e.state()
	d := s.CmdLinks.Get("opcua")
	if s.State != state.Running || s.DeployRev != b || d == "" || s.Drivers.Get("opcua") == "" {
		t.Fatalf("%+v", s)
	}
	hex := strings.TrimPrefix(d, "sha256:")
	if _, err := os.Stat(filepath.Join(e.a.P.CmdLinksDir(), "opcua", hex, "lib", "opcua-link.jar")); err != nil {
		t.Fatal("link pack not unpacked")
	}
	cf, err := os.ReadFile(filepath.Join(e.a.P.Current(), "render", "compose.cmd.yaml"))
	if err != nil || !strings.Contains(string(cf), `CMD_LINKS: "opcua"`) ||
		!strings.Contains(string(cf), "- /opt/iiot/cmdlinks/opcua/"+hex+":/opt/iiot/cmdlinks/opcua:ro") {
		t.Fatalf("compose.cmd.yaml:\n%s", cf)
	}
	found := false
	for _, c := range e.d.cs {
		found = found || c.Service == "cmd"
	}
	if !found {
		t.Fatalf("cmd not running: %+v", e.d.cs)
	}
	list, _ := e.a.CmdLinks(context.Background())
	if len(list) != 1 || list[0].Version != "2.0.0" || list[0].Reviewers != 2 || len(list[0].Devices) != 1 || list[0].Devices[0] != "PLC-03" {
		t.Fatalf("cmdlink ls: %+v", list)
	}
	// state.json 의 적용 조합에 cmdlinks{name: digest}
	raw, _ := os.ReadFile(e.a.P.StateFile())
	if !strings.Contains(string(raw), `"cmdlinks": {`) {
		t.Fatalf("state.json: %s", raw)
	}
	// 명령 링크를 빼면 덧씌움이 비고 cmd 가 다시 만들어진다
	noLink := strings.Replace(edgeConfigDrivers("{name: opcua}", devPLC03), "profiles: [core]", "profiles: [core, cmd]", 1)
	e.pushConfig(noLink, true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	cf, _ = os.ReadFile(filepath.Join(e.a.P.Current(), "render", "compose.cmd.yaml"))
	if string(cf) != "services: {}\n" || e.state().CmdLinks != "" {
		t.Fatalf("%q %+v", cf, e.state().CmdLinks)
	}
}

// S3-38: 번들 키로 서명한 링크, 저장소·kind·미디어 타입이 어긋난 팩, review.reviewers 1, minCmdVer 미달, 스키마 없음
// → 풀지 않음, 종료 20, 기존 링크 유지.
func TestCmdLinkRejected(t *testing.T) {
	cases := map[string]struct {
		push func(e *driverEnv) string
		want string
	}{
		"bundle-key": {func(e *driverEnv) string { return e.pushCmdLink("opcua", cmdlinkYAML("opcua", "2.0.1", ""), e.cosign) }, "signature"},
		"unsigned":   {func(e *driverEnv) string { return e.pushCmdLink("opcua", cmdlinkYAML("opcua", "2.0.1", ""), nil) }, "signature"},
		"reviewers": {func(e *driverEnv) string {
			return e.pushCmdLink("opcua", strings.Replace(cmdlinkYAML("opcua", "2.0.1", ""), "reviewers: 2", "reviewers: 1", 1), e.driverKey)
		}, "review.reviewers must be >= 2 for a command link"},
		"min-cmd-ver": {func(e *driverEnv) string {
			return e.pushCmdLink("opcua", strings.Replace(cmdlinkYAML("opcua", "2.0.1", ""), "minCmdVer: 3.0.0", "minCmdVer: 3.1.0", 1), e.driverKey)
		}, "minCmdVer 3.1.0 > cmd 3.0.0"},
		"kind": {func(e *driverEnv) string {
			return e.pushCmdLink("opcua", strings.Replace(cmdlinkYAML("opcua", "2.0.1", ""), "kind: EdgeCommandLink", "kind: EdgeDriver", 1), e.driverKey)
		}, "kind must be EdgeCommandLink"},
		"driver-in-cmdlink-repo": {func(e *driverEnv) string {
			return e.pushPackTo("iiot/edge-cmdlink/opcua", linkType, linkLayer,
				map[string]string{"driver.yaml": driverYAML("opcua", "2.0.1", ""), "schema/connector.schema.json": anySchema}, e.driverKey)
		}, "pack is a collector driver (driver.yaml), not a command link"},
		"driver-media-type": {func(e *driverEnv) string {
			return e.pushPackTo("iiot/edge-cmdlink/opcua", driverType, driverLayer,
				map[string]string{"cmdlink.yaml": cmdlinkYAML("opcua", "2.0.1", ""), "schema/connector.schema.json": anySchema}, e.driverKey)
		}, "not a command link pack"},
		"no-schema": {func(e *driverEnv) string {
			return e.pushPackTo("iiot/edge-cmdlink/opcua", linkType, linkLayer, map[string]string{"cmdlink.yaml": cmdlinkYAML("opcua", "2.0.1", "")}, e.driverKey)
		}, "schema/connector.schema.json"},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			e, _ := runningLinks(t)
			cur := e.state().CmdLinks.Get("opcua")
			bad := c.push(e)
			err := e.a.Sync(context.Background())
			if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), c.want) {
				t.Fatalf("want 20 %q, got %v", c.want, err)
			}
			if _, err := os.Stat(e.a.P.CmdLinkDir("opcua", bad)); !os.IsNotExist(err) {
				t.Fatal("rejected pack unpacked")
			}
			if s := e.state(); s.CmdLinks.Get("opcua") != cur || s.State != state.Running {
				t.Fatalf("%+v", s)
			}
		})
	}
}

// S3-39: 명령 링크 갱신이 헬스 게이트 실패 → 그 링크만 직전 버전, 수집 무중단 (종료 21, partial).
func TestCmdLinkHealthGateOnlyThatLink(t *testing.T) {
	e, _ := runningLinks(t)
	good := e.state().CmdLinks.Get("opcua")
	drv := e.state().Drivers.Get("opcua")
	collectorStart := ""
	for _, c := range e.d.cs {
		if c.Service == "collector-opcua" {
			collectorStart = c.StartedAt.String()
		}
	}
	bad := e.pushCmdLink("opcua", cmdlinkYAML("opcua", "2.0.9", ""), e.driverKey)
	e.d.failMarker = strings.TrimPrefix(bad, "sha256:")
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitApply || !strings.Contains(err.Error(), "cmdlink opcua") {
		t.Fatalf("want 21, got %v", err)
	}
	s := e.state()
	if s.CmdLinks.Get("opcua") != good || s.Drivers.Get("opcua") != drv || s.State != state.Running || s.LastApply.Result != "partial" {
		t.Fatalf("%+v last=%+v", s, s.LastApply)
	}
	if !s.IsCmdLinkFailed("opcua", bad) {
		t.Fatalf("failed=%v", s.FailedCmdLinks)
	}
	for _, c := range e.d.cs {
		if c.Health != "healthy" {
			t.Fatalf("not healthy after link rollback: %+v", c)
		}
		if c.Service == "collector-opcua" && c.StartedAt.String() != collectorStart {
			t.Fatal("collector restarted")
		}
	}
	// 같은 다이제스트는 다시 시도하지 않는다
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "not retried") {
		t.Fatalf("second sync: %v", err)
	}
}

// cmdlink rollback 명령: 직전 다이제스트로, 없으면 22.
func TestCmdLinkRollbackCommand(t *testing.T) {
	e, _ := runningLinks(t)
	if err := e.a.CmdLinkRollback(context.Background(), "opcua"); CodeOf(err) != ExitRollback {
		t.Fatalf("want 22, got %v", err)
	}
	v1 := e.state().CmdLinks.Get("opcua")
	v2 := e.pushCmdLink("opcua", cmdlinkYAML("opcua", "2.0.1", ""), e.driverKey)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if e.state().CmdLinks.Get("opcua") != v2 || e.state().PrevCmdLinks["opcua"] != v1 {
		t.Fatalf("%+v", e.state())
	}
	if err := e.a.CmdLinkRollback(context.Background(), "opcua"); err != nil {
		t.Fatal(err)
	}
	s := e.state()
	if s.CmdLinks.Get("opcua") != v1 || !s.IsCmdLinkFailed("opcua", v2) {
		t.Fatalf("%+v", s)
	}
	cf, _ := os.ReadFile(filepath.Join(e.a.P.Current(), "render", "compose.cmd.yaml"))
	if !strings.Contains(string(cf), strings.TrimPrefix(v1, "sha256:")) {
		t.Fatalf("%s", cf)
	}
}

// 번들에 cmdLinkTemplate 이 없으면 commandLinks 를 쓴 설정은 거부한다.
func TestCmdLinkNeedsTemplate(t *testing.T) {
	e, b, _ := running(t)
	e.pushConfig(strings.Replace(edgeConfigLinks(), "drivers: [{name: opcua}]\n", "", 1), true)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle {
		t.Fatalf("got %v", err)
	}
	if e.state().DeployRev != b {
		t.Fatal("changed")
	}
}

// 계약 2.0 이 아닌 번들 (1.x) 은 분명한 문구로 거부한다 (D-1a).
func TestBundleContractVersion(t *testing.T) {
	e, b, _ := running(t)
	d := e.pushBundleMeta("ring-25", compose("v1x"), "apiVersion: iiot/v1\nkind: EdgeBundle\nversion: 2.0.0\ncontractVer: \"1.1\"\nminAgentVer: 1.1.0\n", true)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), `contractVer "1.1"`) || !strings.Contains(err.Error(), "accepts only contract 2.0") {
		t.Fatalf("got %v", err)
	}
	if _, err := os.Stat(e.a.P.ReleaseDir(d)); !os.IsNotExist(err) {
		t.Fatal("rejected bundle unpacked")
	}
	if s := e.state(); s.DeployRev != b || s.State != state.Running {
		t.Fatalf("%+v", s)
	}
}

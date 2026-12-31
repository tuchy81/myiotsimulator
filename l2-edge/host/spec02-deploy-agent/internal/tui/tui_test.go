package tui

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/myiot/iiot-agent/internal/agent"
	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/paths"
	"github.com/myiot/iiot-agent/internal/state"
)

func i64(v int64) *int64 { return &v }

func snapshot(now time.Time, stale bool) *Snapshot {
	ts := now.UnixMilli() - 1000
	if stale {
		ts = now.UnixMilli() - 20000
	}
	es := &agent.EdgeStatus{Ts: ts, EdgeNodeID: "WELD-EDGE-012",
		Uplink: &agent.EdgeUplink{BrokerConnected: true, HostStateOnline: true, JournalState: "LIVE", BufferRemainH: 71.8},
		Collectors: []agent.EdgeCollector{
			{Service: "collector-opcua", Driver: "opcua", DriverVer: "1.0.0", Devices: []agent.EdgeDevice{{DeviceID: "PLC-03", Connected: true, LastCollectTs: i64(now.UnixMilli() - 400), Tags: 4, TagsGood: 4, RatePerSec: 4}}},
			{Service: "collector-modbus", Driver: "modbus", Devices: []agent.EdgeDevice{{DeviceID: "PUMP-01", Connected: false, Tags: 8, TagsGood: 0}}},
		}}
	st := &agent.Status{State: state.Running, AgentVersion: "1.1.0", EdgeNodeID: "WELD-EDGE-012", Ring: "ring-25", BundleVersion: "2.0.0",
		DeployRev: "sha256:3f9a2c1aaaa", ConfigRev: "sha256:b71e0d4bbbb", EdgeStatus: es, EdgeStatusStale: stale, CmdSwitch: "disabled",
		Cert:     &agent.CertInfo{CN: "WELD-EDGE-012", OU: "HHI-D01-P03", NotAfter: "2027-12-30T00:00:00Z", DaysLeft: 364, Serial: "4A:1F:22:33:9C"},
		LastSync: &state.SyncRecord{EndTs: now.UnixMilli() - 120000, Result: "no_change"}, NextAutoSyncTs: now.Add(192 * time.Second).UnixMilli()}
	var cs []dockerx.Container
	for _, n := range []string{"collector-opcua", "collector-modbus", "cmd", "health", "localbus", "uplink"} {
		cs = append(cs, dockerx.Container{Service: n, State: "running", Health: "healthy"})
	}
	return &Snapshot{Now: now, S: st, State: &state.State{}, Containers: cs, Stats: map[string]Stat{"uplink": {CPU: "3%", Mem: "412M/2G"}}, Hist: newHistory()}
}

// S2-25: 홈 화면이 80×24 에 잘리지 않는다. 값은 상태와 Docker 에서 온다. 상태는 글자로도 쓴다.
func TestHomeFits80x24(t *testing.T) {
	now := time.Date(2026, 12, 31, 11, 43, 7, 0, time.Local)
	s := snapshot(now, false)
	for _, color := range []bool{false, true} {
		lines := renderHome(s, &view{screen: "home", area: areaServices}, true, 80, 24, painter{on: color})
		if len(lines) != 24 {
			t.Fatalf("lines %d", len(lines))
		}
		for i, l := range lines {
			if w := Width(l); w > 80 {
				t.Errorf("line %d width %d: %q", i, w, l)
			}
		}
		all := stripANSI(strings.Join(lines, "\n"))
		for _, want := range []string{"WELD-EDGE-012 @ HHI-D01-P03", "RUNNING", "11:43:07", "PLC-03", "PUMP-01", "끊김", "연결", "4/4", "0.4초 전",
			"저널", "LIVE", "71.8h", "> uplink", "healthy", "412M/2G", "잔여 364일", "4A:1F:…:9C", "성공 (변경 없음)", "3분 12초 뒤", "명령 스위치", "꺼짐", "s 동기화", "q 종료", "삭제 0"} {
			if !strings.Contains(all, want) {
				t.Errorf("home missing %q\n%s", want, all)
			}
		}
		// 서비스 순서: uplink, localbus, health, cmd, collector-*
		if strings.Index(all, "uplink  ") > strings.Index(all, "localbus") || strings.Index(all, "cmd  ") > strings.Index(all, "collector-modbus") {
			t.Errorf("service order\n%s", all)
		}
	}
}

// S2-27: edge-status.json 이 15초보다 오래되면 수집 영역에 "상태 정보 지연", 서비스 영역은 그대로.
func TestStale(t *testing.T) {
	now := time.Now()
	s := snapshot(now, true)
	all := strings.Join(renderHome(s, &view{screen: "home"}, false, 80, 24, painter{}), "\n")
	if !strings.Contains(all, "상태 정보 지연") || strings.Contains(all, "PLC-03") || strings.Contains(all, "LIVE") || !strings.Contains(all, "collector-opcua") {
		t.Fatalf("%s", all)
	}
	det := strings.Join(renderService(s, "uplink", nil, false, 80, 24, painter{}), "\n")
	if !strings.Contains(det, "상태 정보 지연") {
		t.Fatalf("%s", det)
	}
}

// S2-34: 일반 계정이면 s·r·x 메뉴가 없다.
func TestRootOnlyKeys(t *testing.T) {
	s := snapshot(time.Now(), false)
	user := strings.Join(renderHome(s, &view{screen: "home"}, false, 80, 24, painter{}), "\n")
	root := strings.Join(renderHome(s, &view{screen: "home"}, true, 80, 24, painter{}), "\n")
	if strings.Contains(user, "s 동기화") || strings.Contains(user, "r 갱신") || strings.Contains(user, "x 재시작") || !strings.Contains(user, "조회 전용") {
		t.Fatalf("user footer: %s", user)
	}
	if !strings.Contains(root, "s 동기화") || !strings.Contains(root, "x 재시작") {
		t.Fatalf("root footer: %s", root)
	}
	if h := strings.Join(renderHelp(false, 80, 24, painter{}), "\n"); strings.Contains(h, "지금 동기화 (y/N") {
		t.Fatal("help shows mutation keys to non-root")
	}
	u := &ui{root: false, v: &view{screen: "home", area: areaServices}, snap: s}
	u.key(context.Background(), "s")
	if u.prompt != nil || !strings.Contains(u.v.message, "root") {
		t.Fatalf("non-root s: %+v", u.v)
	}
}

// S2-26: ↑↓ 로 서비스 선택 후 Enter → 그 서비스 상세, Esc → 홈.
func TestNavigation(t *testing.T) {
	s := snapshot(time.Now(), false)
	u := &ui{root: true, v: &view{screen: "home", area: areaServices}, snap: s, hist: newHistory(), a: nil}
	u.key(context.Background(), "down")
	if u.v.svcSel != 1 {
		t.Fatal(u.v.svcSel)
	}
	u.key(context.Background(), "tab") // → 인증서
	u.key(context.Background(), "enter")
	if u.v.screen != "cert" {
		t.Fatal(u.v.screen)
	}
	u.key(context.Background(), "esc")
	if u.v.screen != "home" {
		t.Fatal(u.v.screen)
	}
	det := strings.Join(renderService(s, "localbus", []string{"log line 1", "log line 2"}, true, 80, 24, painter{}), "\n")
	if !strings.Contains(det, "서비스 localbus") || !strings.Contains(det, "log line 2") || !strings.Contains(det, "최근 로그") {
		t.Fatalf("%s", det)
	}
	for _, l := range strings.Split(det, "\n") {
		if Width(l) > 80 {
			t.Fatalf("detail too wide: %q", l)
		}
	}
	dev := strings.Join(renderDevice(s, "PLC-03", 80, 24, painter{}), "\n")
	if !strings.Contains(dev, "GOOD 4 / 전체 4") {
		t.Fatalf("%s", dev)
	}
}

type nullDocker struct{ cs []dockerx.Container }

func (n *nullDocker) ComposePull(context.Context, dockerx.Project) error    { return nil }
func (n *nullDocker) ComposeUp(context.Context, dockerx.Project, int) error { return nil }
func (n *nullDocker) ComposeDown(context.Context, dockerx.Project) error    { return nil }
func (n *nullDocker) ComposeImages(context.Context, dockerx.Project) ([]string, error) {
	return nil, nil
}
func (n *nullDocker) ComposeServices(context.Context, dockerx.Project) ([]string, error) {
	return nil, nil
}
func (n *nullDocker) Containers(context.Context) ([]dockerx.Container, error) { return n.cs, nil }
func (n *nullDocker) Restart(context.Context, string) error                   { return nil }
func (n *nullDocker) Remove(context.Context, string) error                    { return nil }
func (n *nullDocker) Version(context.Context) string                          { return "27.3.1" }
func (n *nullDocker) Raw(context.Context, ...string) ([]byte, error)          { return nil, nil }
func (n *nullDocker) Signal(context.Context, string, string) error            { return nil }
func (n *nullDocker) Exec(context.Context, string, ...string) (int, []byte, error) {
	return 0, nil, nil
}

// S2-33: 터미널이 아닌 곳에서 ui --once → 글자 출력 후 종료 0. 색 이스케이프 없음.
func TestOnceNonTTY(t *testing.T) {
	root := t.TempDir()
	p := paths.New(root)
	a := agent.New(p, true)
	a.Log = log.New(io.Discard, "", 0)
	a.Docker = &nullDocker{cs: []dockerx.Container{{Service: "uplink", Name: "iiot-edge-uplink-1", State: "running", Health: "healthy"}}}
	os.MkdirAll(filepath.Dir(p.EdgeStatusFile()), 0o755)
	b, _ := json.Marshal(agent.EdgeStatus{Ts: time.Now().UnixMilli(), Collectors: []agent.EdgeCollector{{Service: "collector-opcua", Driver: "opcua",
		Devices: []agent.EdgeDevice{{DeviceID: "PLC-03", Connected: true, Tags: 4, TagsGood: 3}}}}})
	os.WriteFile(p.EdgeStatusFile(), b, 0o644)
	var out bytes.Buffer
	if code := Run(context.Background(), a, Options{Out: &out}); code != 0 {
		t.Fatal(code)
	}
	s := out.String()
	if strings.Contains(s, "\x1b[") || !strings.Contains(s, "uplink") || !strings.Contains(s, "PLC-03") || !strings.Contains(s, "3/4") || !strings.Contains(s, "UNENROLLED") {
		t.Fatalf("%s", s)
	}
	if n := strings.Count(s, "\n"); n > 24 {
		t.Fatalf("lines %d", n)
	}
}

func TestWidth(t *testing.T) {
	if Width("장치") != 4 || Width("ab") != 2 || Width("\x1b[32mok\x1b[0m") != 2 || Width("─●") != 2 {
		t.Fatal("width")
	}
	if f := Fit("가나다라", 5); Width(f) != 5 || !strings.HasSuffix(strings.TrimRight(f, " "), "…") {
		t.Fatalf("%q", f)
	}
}

func stripANSI(s string) string {
	var b strings.Builder
	esc := false
	for _, r := range s {
		switch {
		case esc:
			if r >= '@' && r <= '~' && r != '[' {
				esc = false
			}
		case r == 0x1b:
			esc = true
		default:
			b.WriteRune(r)
		}
	}
	return b.String()
}

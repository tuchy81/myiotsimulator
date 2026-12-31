package tui

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log"
	"os"
	"path/filepath"
	"regexp"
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
	why := "E_LOCAL_DISABLED"
	es := &agent.EdgeStatus{Ts: ts, EdgeNodeID: "WELD-EDGE-012",
		Uplink: &agent.EdgeUplink{BrokerConnected: true, HostStateOnline: true, JournalState: "LIVE", BufferRemainH: 71.8, BacklogRows: 3, BufferBytes: 1536},
		Collectors: []agent.EdgeCollector{
			{Service: "collector-opcua", Driver: "opcua", DriverVer: "1.0.0", Devices: []agent.EdgeDevice{{DeviceID: "PLC-03", Connected: true, LastCollectTs: i64(now.UnixMilli() - 400), Tags: 4, TagsGood: 4, RatePerSec: 4}}},
			{Service: "collector-modbus", Driver: "modbus", Devices: []agent.EdgeDevice{{DeviceID: "PUMP-01", Connected: false, Tags: 8, TagsGood: 0}}},
		},
		Cmd: &agent.EdgeCmd{Received: 2, Verified: 1, Rejected: 1, Last: &agent.EdgeCmdLast{CommandID: "c0ffee001234", Stage: "REJECTED", ReasonCode: &why, Ts: now.UnixMilli() - 5000}}}
	pair := state.Pair{DeployRev: "sha256:3f9a2c1aaaa", ConfigRev: "sha256:b71e0d4bbbb"}
	st := &agent.Status{State: state.Running, AgentVersion: "1.1.0", EdgeNodeID: "WELD-EDGE-012", Ring: "ring-25", BundleVersion: "2.0.0",
		Registry: "harbor.p03.local:5000", RA: "https://est.p03.local:8443", SyncIntervalS: 300,
		DeployRev: pair.DeployRev, ConfigRev: pair.ConfigRev, EdgeStatus: es, EdgeStatusStale: stale, CmdSwitch: "disabled",
		Cert:      &agent.CertInfo{CN: "WELD-EDGE-012", OU: "HHI-D01-P03", NotAfter: "2027-12-30T00:00:00Z", DaysLeft: 364, Serial: "4A:1F:22:33:9C"},
		LastApply: &state.ApplyResult{Ts: now.UnixMilli() - 187000, Pair: pair, Result: "ok"},
		LastSync:  &state.SyncRecord{EndTs: now.UnixMilli() - 120000, Result: "no_change", Trigger: "auto"}, NextAutoSyncTs: now.Add(192 * time.Second).UnixMilli()}
	var cs []dockerx.Container
	for _, n := range []string{"collector-opcua", "collector-modbus", "cmd", "health", "localbus", "uplink"} {
		cs = append(cs, dockerx.Container{Service: n, State: "running", Health: "healthy"})
	}
	return &Snapshot{Now: now, S: st, State: &state.State{Pair: state.Pair{DeployRev: pair.DeployRev, ConfigRev: pair.ConfigRev, CmdLinks: "opcua=sha256:aaaabbbbccccdddd"}}, Containers: cs,
		Stats: map[string]Stat{"uplink": {CPU: "3%", Mem: "412M/2G"}}, Hist: newHistory(),
		Host:       &agent.HostMetrics{Ts: now.UnixMilli() - 12000, CPUPct: 11.8, MemPct: 41, Disk: agent.DiskMetrics{RootPct: 15.5, BufferPct: 16.2}, ClockOffsetMs: -4, DockerVer: "27.5.1"},
		Daemon:     Daemon{Running: true, Kind: "process", PID: 42},
		JournalDir: "/var/lib/iiot/buffer",
		CmdLinks:   []agent.CmdLinkInfo{{Name: "opcua", Version: "1.0.0", Digest: "sha256:aaaabbbbccccdddd", Devices: []string{"PLC-03"}}},
		Events:     []event{{Ts: now.Add(-2 * time.Second), Level: lvOK, Format: "상태: %s → %s", Args: []interface{}{"SYNCING", "RUNNING"}}}}
}

// S2-25: 홈 화면이 80×24 에 잘리지 않는다. 값은 상태와 Docker, 지표 파일에서 온다. 상태는 글자로도 쓴다.
func TestHomeFits80x24(t *testing.T) {
	now := time.Date(2026, 12, 31, 11, 43, 7, 0, time.Local)
	s := snapshot(now, false)
	for _, lang := range []string{"ko", "en"} {
		for _, color := range []bool{false, true} {
			for _, root := range []bool{false, true} {
				lines := renderHome(s, &view{screen: "home"}, root, 80, 24, painter{on: color, lang: lang})
				if len(lines) != 24 {
					t.Fatalf("lines %d", len(lines))
				}
				for i, l := range lines {
					if w := Width(l); w != 80 {
						t.Errorf("%s line %d width %d: %q", lang, i, w, l)
					}
					if strings.Contains(stripANSI(l), "…") && !strings.Contains(l, "sha256:") {
						t.Errorf("%s line %d truncated: %q", lang, i, stripANSI(l))
					}
				}
			}
		}
	}
	all := stripANSI(strings.Join(renderHome(s, &view{screen: "home"}, true, 100, 30, painter{on: true}), "\n"))
	for _, want := range []string{"IoT 엣지 관리 화면 (C15) | WELD-EDGE-012 @ HHI-D01-P03 | 에이전트 1.1.0", "11:43:07",
		"─ 에이전트 ─", "RUNNING", "실행 중  [process]", "2.0.0 sha256:3f9a2c1aaaa", "설정 sha256:b71e0d4bbbb", "링 ring-25",
		"364일 남음 (2027-12-30 까지)", "2분 전 성공 (변경 없음) · 다음 3분 12초 뒤 (주기 5m)", "ok 12-31 11:40 sha256:3f9a2c1aaaa",
		"LIVE   브로커 연결   미전송 3 (1.5KB)   버림 0   [u] 자세히", "harbor.p03.local:5000   RA https://est.p03.local:8443",
		"─ 호스트 ─", "CPU 11.8%   메모리 41.0%   디스크 / 15.5%   저널 파티션 16.2%", "시각 차이 -4ms   Docker 27.5.1   지표 12초 전",
		"─ 컨테이너 6 ─", "서비스", "헬스", "설비", " > uplink", "healthy", "PLC-03", "PUMP-01(끊김)",
		"─ 이벤트 ─", "11:43:05 상태: SYNCING → RUNNING",
		"[↑↓]선택 [Enter]상세 [s]동기화 [b]롤백 [n]인증서 [r]재시작 [l]로그 [u]저널 [c]명령 [a]에이전트로그", "[d]진단 [L]English [q]끝내기"} {
		if !strings.Contains(all, want) {
			t.Errorf("home missing %q\n%s", want, all)
		}
	}
	// 서비스 순서: uplink, localbus, health, cmd, collector-*
	if strings.Index(all, "uplink  ") > strings.Index(all, "localbus") || strings.Index(all, "cmd  ") > strings.Index(all, "collector-modbus") {
		t.Errorf("service order\n%s", all)
	}
	// 선택한 줄은 반전이고 그 안에서 색이 반전을 끊지 않는다
	for _, l := range renderHome(s, &view{screen: "home"}, true, 100, 30, painter{on: true}) {
		if strings.Contains(l, " > uplink") && (!strings.HasPrefix(l, invert) || strings.Contains(l, green)) {
			t.Errorf("selected row: %q", l)
		}
	}
}

// [L]: 영어 화면. 표에 없는 글자가 한국어로 남지 않는다 (에이전트가 만든 글은 예외).
func TestEnglish(t *testing.T) {
	s := snapshot(time.Date(2026, 12, 31, 11, 43, 7, 0, time.Local), false)
	p := painter{lang: "en"}
	home := strings.Join(renderHome(s, &view{screen: "home"}, true, 110, 30, p), "\n")
	for _, want := range []string{"IoT Edge Console (C15)", "Daemon", "364 days left (until 2027-12-30)", "OK (no change)", "unsent 3", "PUMP-01(DISCONNECTED)",
		"[s]Sync", "[b]Rollback", "[L]한국어", "[q]Quit", "state: SYNCING → RUNNING"} {
		if !strings.Contains(home, want) {
			t.Errorf("en home missing %q\n%s", want, home)
		}
	}
	screens := map[string]string{
		"home":    strings.ReplaceAll(home, "[L]한국어", ""),
		"service": strings.Join(renderService(s, "collector-opcua", nil, true, 110, 30, p), "\n"),
		"uplink":  strings.Join(renderService(s, "uplink", nil, true, 110, 30, p), "\n"),
		"sync":    strings.Join(renderSync(s, true, 110, 30, p), "\n"),
		"journal": strings.Join(renderJournal(s, true, 110, 30, p), "\n"),
		"cmd":     strings.Join(renderCmd(s, true, 110, 30, p), "\n"),
		"help":    strings.ReplaceAll(strings.Join(renderHelp(true, 110, 30, p), "\n"), "한국어 / English", ""),
		"help2":   strings.ReplaceAll(strings.Join(renderHelp(false, 110, 30, p), "\n"), "한국어 / English", ""),
	}
	for name, txt := range screens {
		for _, r := range txt {
			if r >= 0xAC00 && r <= 0xD7A3 {
				t.Errorf("%s: Korean left in English screen:\n%s", name, txt)
				break
			}
		}
	}
}

// 소스에 쓴 화면 글자가 모두 영어 표에 있다.
func TestEnglishTableCovers(t *testing.T) {
	pats := []*regexp.Regexp{
		regexp.MustCompile(`\.t\("((?:[^"\\]|\\.)*)"\)`), regexp.MustCompile(`\.f\("((?:[^"\\]|\\.)*)"`),
		regexp.MustCompile(`keyItem\{"[^"]*", "([^"]*)"\}`), regexp.MustCompile(`\brow\("[^"]*", "([^"]*)"\)`), regexp.MustCompile(`\bkv\("([^"]*)"`),
		regexp.MustCompile(`(?:emit|note|events\.add)\(\w+, "((?:[^"\\]|\\.)*)"`), regexp.MustCompile(`Format: "((?:[^"\\]|\\.)*)"`),
		regexp.MustCompile(`status\("([^"]*)"\)`),
	}
	for _, f := range []string{"screens.go", "tui.go", "events.go"} {
		b, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		for _, re := range pats {
			for _, m := range re.FindAllStringSubmatch(string(b), -1) {
				k := strings.ReplaceAll(m[1], `\"`, `"`)
				if !regexp.MustCompile(`[가-힣]`).MatchString(k) {
					continue
				}
				if _, ok := enText[k]; !ok {
					t.Errorf("%s: no English for %q", f, k)
				}
			}
		}
	}
	for k, v := range enText {
		if strings.Count(k, "%") != strings.Count(v, "%") {
			t.Errorf("format verbs differ: %q → %q", k, v)
		}
	}
}

// S2-27: edge-status.json 이 15초보다 오래되면 저널 줄에 "상태 정보 지연", 컨테이너 표는 그대로.
func TestStale(t *testing.T) {
	now := time.Now()
	s := snapshot(now, true)
	all := strings.Join(renderHome(s, &view{screen: "home"}, false, 80, 24, painter{}), "\n")
	if !strings.Contains(all, "상태 정보 지연") || strings.Contains(all, "끊김") || strings.Contains(all, "LIVE") || !strings.Contains(all, "   cmd  ") {
		t.Fatalf("%s", all)
	}
	for name, det := range map[string]string{
		"uplink":  strings.Join(renderService(s, "uplink", nil, false, 80, 24, painter{}), "\n"),
		"journal": strings.Join(renderJournal(s, false, 80, 24, painter{}), "\n"),
		"cmd":     strings.Join(renderCmd(s, false, 80, 24, painter{}), "\n"),
	} {
		if !strings.Contains(det, "상태 정보 지연") || strings.Contains(det, "저널 상태") || strings.Contains(det, "받음 2") {
			t.Fatalf("%s: %s", name, det)
		}
	}
}

// S2-34: 일반 계정이면 변경 조작(롤백, 재시작, 지금 동기화, 지금 갱신, 스위치)이 메뉴에 없고 키도 동작하지 않는다.
func TestRootOnlyKeys(t *testing.T) {
	s := snapshot(time.Now(), false)
	join := func(l []string) string { return strings.Join(l, "\n") }
	user := join(renderHome(s, &view{screen: "home"}, false, 80, 24, painter{}))
	root := join(renderHome(s, &view{screen: "home"}, true, 80, 24, painter{}))
	if strings.Contains(user, "[b]") || strings.Contains(user, "[r]") || !strings.Contains(user, "조회 전용") || !strings.Contains(user, "[s]동기화") {
		t.Fatalf("user footer: %s", user)
	}
	if !strings.Contains(root, "[b]롤백") || !strings.Contains(root, "[r]재시작") || strings.Contains(root, "조회 전용") {
		t.Fatalf("root footer: %s", root)
	}
	for _, x := range []string{join(renderSync(s, false, 80, 24, painter{})), join(renderCert(s, false, 80, 24, painter{})),
		join(renderCmd(s, false, 80, 24, painter{})), join(renderService(s, "cmd", nil, false, 80, 24, painter{})), join(renderHelp(false, 80, 24, painter{}))} {
		for _, bad := range []string{"지금 동기화 ", "[b]", "[r]", "[t]", "지금 갱신 "} {
			if strings.Contains(x, bad) {
				t.Fatalf("non-root sees %q:\n%s", bad, x)
			}
		}
	}
	if x := join(renderSync(s, true, 80, 24, painter{})); !strings.Contains(x, "[s]지금 동기화 [b]롤백") {
		t.Fatalf("root sync: %s", x)
	}
	for _, c := range []struct{ screen, key string }{{"home", "b"}, {"home", "r"}, {"sync", "s"}, {"sync", "b"}, {"cert", "r"}, {"cmd", "t"}, {"service", "r"}} {
		u := &ui{root: false, v: &view{screen: c.screen, target: "cmd"}, snap: s}
		u.key(context.Background(), c.key)
		if u.prompt != nil || u.op != nil || !strings.Contains(u.v.message, "root") {
			t.Fatalf("non-root %s/%s: prompt=%v msg=%q", c.screen, c.key, u.prompt, u.v.message)
		}
	}
}

// S2-26: ↑↓ 로 컨테이너 선택 후 Enter → 그 컨테이너 상세, Esc → 홈. 키마다 화면이 열린다.
func TestNavigation(t *testing.T) {
	s := snapshot(time.Now(), false)
	u := &ui{root: true, v: &view{screen: "home"}, snap: s, hist: newHistory(), a: nil}
	u.key(context.Background(), "down")
	if u.v.svcSel != 1 {
		t.Fatal(u.v.svcSel)
	}
	for k, want := range map[string]string{"n": "cert", "s": "sync", "u": "journal", "c": "cmd", "?": "help"} {
		u.key(context.Background(), k)
		if u.v.screen != want {
			t.Fatalf("%s → %s", k, u.v.screen)
		}
		u.key(context.Background(), "esc")
		if u.v.screen != "home" {
			t.Fatal(u.v.screen)
		}
	}
	// 언어 전환
	u.key(context.Background(), "L")
	if u.lang != "en" {
		t.Fatal(u.lang)
	}
	u.key(context.Background(), "L")
	// 롤백: 직전 릴리스가 없으면 묻지 않는다. 있으면 y/N
	u.key(context.Background(), "b")
	if u.prompt != nil || !strings.Contains(u.v.message, "직전 릴리스가 없다") {
		t.Fatalf("rollback without previous: %+v", u.v)
	}
	s.State.Previous = &state.Pair{DeployRev: "sha256:0123456789abcdef", ConfigRev: "sha256:b71e0d4bbbb"}
	u.key(context.Background(), "b")
	if u.prompt == nil || !u.prompt.yesNo || !strings.Contains(u.prompt.label, "sha256:0123456789ab…") {
		t.Fatalf("rollback prompt: %+v", u.prompt)
	}
	u.key(context.Background(), "n") // y 가 아니면 취소
	if u.prompt != nil || u.op != nil {
		t.Fatal("rollback not cancelled")
	}
	// 재시작: 선택한 컨테이너 이름을 물어본다 (두 번째 = localbus)
	u.key(context.Background(), "r")
	if u.prompt == nil || !strings.Contains(u.prompt.label, "localbus") {
		t.Fatalf("restart prompt: %+v", u.prompt)
	}
	u.key(context.Background(), "esc")

	det := strings.Join(renderService(s, "localbus", []string{"log line 1", "log line 2"}, true, 80, 24, painter{}), "\n")
	if !strings.Contains(det, "컨테이너 localbus") || !strings.Contains(det, "log line 2") || !strings.Contains(det, "최근 로그") || !strings.Contains(det, "[r]재시작") {
		t.Fatalf("%s", det)
	}
	for _, l := range strings.Split(det, "\n") {
		if Width(l) > 80 {
			t.Fatalf("detail too wide: %q", l)
		}
	}
	col := strings.Join(renderService(s, "collector-opcua", nil, true, 100, 30, painter{}), "\n")
	if !strings.Contains(col, "PLC-03") || !strings.Contains(col, "태그 GOOD 4 / 전체 4") {
		t.Fatalf("%s", col)
	}
	jr := strings.Join(renderJournal(s, true, 100, 30, painter{}), "\n")
	for _, want := range []string{"저널 상태", "LIVE", "3행", "71.8h", "REPLAY", "/var/lib/iiot/buffer"} {
		if !strings.Contains(jr, want) {
			t.Fatalf("journal missing %q:\n%s", want, jr)
		}
	}
	cm := strings.Join(renderCmd(s, true, 100, 30, painter{}), "\n")
	for _, want := range []string{"로컬 명령 스위치", "꺼짐", "E_LOCAL_DISABLED", "받음 2  검증 1  거부 1", "명령 링크 1", "opcua", "[t]스위치 켜기/끄기"} {
		if !strings.Contains(cm, want) {
			t.Fatalf("cmd missing %q:\n%s", want, cm)
		}
	}
	sy := strings.Join(renderSync(s, true, 100, 30, painter{}), "\n")
	if !strings.Contains(sy, "직전 릴리스") || !strings.Contains(sy, "명령 링크") || !strings.Contains(sy, "(롤백 대상)") {
		t.Fatalf("%s", sy)
	}
}

// 이벤트: 직전 스냅숏과 달라진 것을 적는다. 첫 관찰은 기준값만 잡는다. 에이전트 로그 줄도 받는다.
func TestEvents(t *testing.T) {
	now := time.Date(2026, 12, 31, 11, 43, 7, 0, time.Local)
	l := newEventLog(func() time.Time { return now }, nil)
	w := &watcher{}
	s := snapshot(now, false)
	w.observe(s, l)
	if n := len(l.snapshot()); n != 0 {
		t.Fatalf("first observe made %d events", n)
	}
	s2 := snapshot(now, false)
	s2.S.State = state.Degraded
	s2.Containers[2].Health = "unhealthy" // cmd
	s2.S.EdgeStatus.Uplink.JournalState = "HOLD"
	s2.S.EdgeStatus.Uplink.BrokerConnected = false
	s2.S.EdgeStatus.Collectors[0].Devices[0].Connected = false
	s2.S.CmdSwitch = "enabled"
	s2.Daemon = Daemon{}
	s2.S.LastSync = &state.SyncRecord{EndTs: now.UnixMilli(), Trigger: "manual", Result: "failed", Summary: "registry unreachable\nmore"}
	w.observe(s2, l)
	var got []string
	for _, e := range l.snapshot() {
		got = append(got, e.text(painter{}))
	}
	all := strings.Join(got, "\n")
	for _, want := range []string{"상태: RUNNING → DEGRADED", "데몬이 멈췄다", "컨테이너 cmd: running/healthy → running/unhealthy", "저널: LIVE → HOLD (미전송 3)",
		"사이트 브로커 끊김", "설비 PLC-03 끊김", "로컬 명령 스위치: 켜짐", "동기화 (manual): 실패 — registry unreachable"} {
		if !strings.Contains(all, want) {
			t.Errorf("events missing %q\n%s", want, all)
		}
	}
	// 변경 없는 자동 동기화는 적지 않는다
	n := len(l.snapshot())
	s2.S.LastSync = &state.SyncRecord{EndTs: now.UnixMilli() + 1, Trigger: "auto", Result: "no_change"}
	w.observe(s2, l)
	if len(l.snapshot()) != n {
		t.Fatalf("auto no_change made an event: %v", l.snapshot()[n:])
	}
	// 에이전트 로그: 줄 단위, 색 수준
	lg := log.New(l, "", 0)
	lg.Printf("적용 시작: deployRev=3f9a2c1 configRev=b71e0d4")
	lg.Printf("적용 실패: health gate")
	ev := l.snapshot()
	if a, b := ev[len(ev)-2], ev[len(ev)-1]; !a.Raw || a.Level != lvHead || b.Level != lvErr || b.text(painter{lang: "en"}) != "적용 실패: health gate" {
		t.Fatalf("%+v %+v", a, b)
	}
}

func TestFindDaemon(t *testing.T) {
	dir := t.TempDir()
	mk := func(pid, cmdline, cgroup string) {
		os.MkdirAll(filepath.Join(dir, pid), 0o755)
		os.WriteFile(filepath.Join(dir, pid, "cmdline"), []byte(cmdline), 0o644)
		os.WriteFile(filepath.Join(dir, pid, "cgroup"), []byte(cgroup), 0o644)
	}
	mk("10", "/usr/bin/iiot-agent\x00ui\x00", "0::/user.slice")
	mk("11", "sh\x00-c\x00iiot-agent run\x00", "0::/")
	if d := findDaemon(dir); d.Running {
		t.Fatalf("%+v", d)
	}
	mk("12", "/usr/bin/iiot-agent\x00run\x00", "0::/")
	if d := findDaemon(dir); !d.Running || d.Kind != "process" || d.PID != 12 {
		t.Fatalf("%+v", d)
	}
	mk("12", "/usr/bin/iiot-agent\x00run\x00", "0::/system.slice/iiot-agent.service")
	if d := findDaemon(dir); d.Kind != "systemd" {
		t.Fatalf("%+v", d)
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
	if strings.Contains(s, "\x1b[") || !strings.Contains(s, "uplink") || !strings.Contains(s, "컨테이너 1") || !strings.Contains(s, "UNENROLLED") || !strings.Contains(s, "없음 (등록 전)") ||
		strings.Contains(s, " > uplink") {
		t.Fatalf("%s", s)
	}
	if n := strings.Count(s, "\n"); n > 24 {
		t.Fatalf("lines %d", n)
	}
	out.Reset()
	if code := Run(context.Background(), a, Options{Out: &out, Lang: "en"}); code != 0 || !strings.Contains(out.String(), "IoT Edge Console") {
		t.Fatalf("%d %s", code, out.String())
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

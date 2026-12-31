package tui

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/myiot/iiot-agent/internal/agent"
	"github.com/myiot/iiot-agent/internal/state"
)

// ---- 이벤트 (홈 화면 아래 칸. ui 가 떠 있는 동안만 기억한다) ----

const (
	lvInfo = iota
	lvOK
	lvWarn
	lvErr
	lvHead // 조작 시작
)

// tr 은 그릴 때 언어에 맞게 옮길 인자다 (예: "성공", "끊김").
type tr string

// event 는 이벤트 한 줄이다. Raw 면 Format 을 그대로 쓴다 (에이전트 로그 줄).
type event struct {
	Ts     time.Time
	Level  int
	Format string
	Args   []interface{}
	Raw    bool
}

func (e event) text(p painter) string {
	if e.Raw {
		return e.Format
	}
	args := make([]interface{}, len(e.Args))
	for i, a := range e.Args {
		if t, ok := a.(tr); ok {
			a = p.t(string(t))
		}
		args[i] = a
	}
	return p.f(e.Format, args...)
}

func (e event) color() string {
	switch e.Level {
	case lvOK:
		return green
	case lvWarn:
		return yellow
	case lvErr:
		return red
	case lvHead:
		return cyan
	}
	return ""
}

const maxEvents = 200

// eventLog 는 이벤트 목록이다. 에이전트 로거의 출력도 받는다 (io.Writer).
type eventLog struct {
	mu    sync.Mutex
	list  []event
	now   func() time.Time
	poke  func()
	carry []byte
}

func newEventLog(now func() time.Time, poke func()) *eventLog {
	return &eventLog{now: now, poke: poke}
}

func (l *eventLog) add(level int, format string, args ...interface{}) {
	l.push(event{Ts: l.now(), Level: level, Format: format, Args: args})
}

func (l *eventLog) push(e event) {
	l.mu.Lock()
	l.list = append(l.list, e)
	if len(l.list) > maxEvents {
		l.list = l.list[len(l.list)-maxEvents:]
	}
	l.mu.Unlock()
	if l.poke != nil {
		l.poke()
	}
}

func (l *eventLog) snapshot() []event {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]event{}, l.list...)
}

// Write 는 ui 안에서 돈 조작(동기화, 갱신, 롤백)의 에이전트 로그 줄을 이벤트로 받는다.
func (l *eventLog) Write(b []byte) (int, error) {
	l.mu.Lock()
	l.carry = append(l.carry, b...)
	var lines []string
	for {
		i := bytes.IndexByte(l.carry, '\n')
		if i < 0 {
			break
		}
		lines = append(lines, strings.TrimRight(string(l.carry[:i]), "\r "))
		l.carry = l.carry[i+1:]
	}
	l.mu.Unlock()
	for _, x := range lines {
		if strings.TrimSpace(x) == "" {
			continue
		}
		l.push(event{Ts: l.now(), Level: logLevel(x), Format: x, Raw: true})
	}
	return len(b), nil
}

// logLevel 은 에이전트 로그 줄의 색을 고른다.
func logLevel(s string) int {
	switch {
	case strings.Contains(s, "실패") || strings.Contains(s, "거부") || strings.Contains(s, "오류") || strings.Contains(s, "못했다"):
		return lvErr
	case strings.Contains(s, "경고") || strings.Contains(s, "주의") || strings.Contains(s, "되돌린다") || strings.Contains(s, "DEGRADED") ||
		strings.Contains(s, "ROLLED_BACK"):
		return lvWarn
	case strings.Contains(s, "완료") || strings.Contains(s, "상태: RUNNING"):
		return lvOK
	case strings.HasSuffix(s, "시작") || strings.Contains(s, "시작:"):
		return lvHead
	}
	return lvInfo
}

// ---- 변화 감시: 데몬이나 다른 CLI 가 바꾼 것도 이벤트로 남긴다 ----

type watcher struct {
	seen       bool
	state      state.Name
	daemon     bool
	containers map[string]string // 서비스 → "state/health"
	restarts   map[string]int
	syncEnd    int64
	applyTs    int64
	serial     string
	stale      bool
	journal    string
	broker     bool
	devices    map[string]bool
	cmdSwitch  string
	lastCmd    string
}

func stateLevel(n state.Name) int {
	switch n {
	case state.Running:
		return lvOK
	case state.Degraded, state.RolledBack, state.Syncing, state.Enrolled:
		return lvWarn
	}
	return lvErr
}

// observe 는 직전 스냅숏과 달라진 것을 이벤트로 적는다. 첫 호출은 기준값만 잡는다.
func (w *watcher) observe(s *Snapshot, l *eventLog) {
	st := s.S
	if st == nil {
		return
	}
	first := !w.seen
	w.seen = true
	emit := func(level int, format string, args ...interface{}) {
		if !first {
			l.add(level, format, args...)
		}
	}
	if st.State != w.state {
		emit(stateLevel(st.State), "상태: %s → %s", string(w.state), string(st.State))
		w.state = st.State
	}
	if s.Daemon.Running != w.daemon {
		if s.Daemon.Running {
			emit(lvOK, "데몬 실행 중 [%s]", s.Daemon.Kind)
		} else {
			emit(lvErr, "데몬이 멈췄다 (자동 동기화·헬스 감시·인증서 갱신이 돌지 않는다)")
		}
		w.daemon = s.Daemon.Running
	}
	cur, rs := map[string]string{}, map[string]int{}
	for _, c := range s.Containers {
		v := c.State + "/" + orDash(c.Health)
		cur[c.Service] = v
		rs[c.Service] = c.Restarts + restartsBy(s, c.Service)
		old, had := w.containers[c.Service]
		switch {
		case !had:
			emit(lvInfo, "컨테이너 %s 생김: %s", c.Service, v)
		case old != v:
			lv := lvWarn
			if c.State == "running" && (c.Health == "healthy" || c.Health == "none" || c.Health == "") {
				lv = lvOK
			} else if c.Health == "unhealthy" || c.State == "exited" || c.State == "dead" {
				lv = lvErr
			}
			emit(lv, "컨테이너 %s: %s → %s", c.Service, old, v)
		}
		if had && rs[c.Service] > w.restarts[c.Service] {
			emit(lvWarn, "컨테이너 %s 재시작 (누계 %d)", c.Service, rs[c.Service])
		}
	}
	for svc := range w.containers {
		if _, ok := cur[svc]; !ok {
			emit(lvWarn, "컨테이너 %s 없어짐", svc)
		}
	}
	w.containers, w.restarts = cur, rs
	if ls := st.LastSync; ls != nil && ls.EndTs != w.syncEnd {
		// 변경 없는 자동 동기화는 5분마다 오므로 적지 않는다
		if !(ls.Trigger == "auto" && ls.Result == "no_change") {
			lv := lvOK
			switch ls.Result {
			case "failed", "rolled_back":
				lv = lvErr
			case "partial", "busy":
				lv = lvWarn
			}
			sum := ""
			if ls.Summary != "" && lv != lvOK {
				sum = " — " + firstLineOf(ls.Summary)
			}
			emit(lv, "동기화 (%s): %s%s", ls.Trigger, tr(syncWord(ls.Result)), sum)
		}
		w.syncEnd = ls.EndTs
	}
	if la := st.LastApply; la != nil && la.Ts != w.applyTs {
		lv := lvOK
		if la.Result != "ok" {
			lv = lvErr
		}
		emit(lv, "적용 %s: 릴리스 %s 설정 %s %s", la.Result, short12(la.Pair.DeployRev), short12(la.Pair.ConfigRev), la.Message)
		w.applyTs = la.Ts
	}
	serial := ""
	if st.Cert != nil {
		serial = st.Cert.Serial
	}
	if serial != w.serial {
		if serial != "" && w.serial != "" {
			emit(lvOK, "인증서 교체: 일련번호 %s, 만료 %s", shortSerial(serial), st.Cert.NotAfter)
		}
		w.serial = serial
	}
	stale := st.EdgeStatusStale || st.EdgeStatus == nil
	if stale != w.stale {
		if stale {
			emit(lvErr, "상태 정보 지연: edge-status.json 이 갱신되지 않는다 (health 컨테이너 확인)")
		} else {
			emit(lvOK, "상태 정보 복구: edge-status.json 이 다시 갱신된다")
		}
		w.stale = stale
	}
	if !stale {
		if u := st.EdgeStatus.Uplink; u != nil {
			if u.JournalState != w.journal {
				lv := lvWarn
				if u.JournalState == "LIVE" {
					lv = lvOK
				}
				emit(lv, "저널: %s → %s (미전송 %d)", orDash(w.journal), orDash(u.JournalState), u.BacklogRows)
				w.journal = u.JournalState
			}
			if u.BrokerConnected != w.broker {
				if u.BrokerConnected {
					emit(lvOK, "사이트 브로커 연결")
				} else {
					emit(lvErr, "사이트 브로커 끊김 (데이터는 저널에 쌓인다)")
				}
				w.broker = u.BrokerConnected
			}
		}
		devs := map[string]bool{}
		for _, d := range s.devices() {
			devs[d.D.DeviceID] = d.D.Connected
			if old, had := w.devices[d.D.DeviceID]; had && old != d.D.Connected {
				if d.D.Connected {
					emit(lvOK, "설비 %s 연결", d.D.DeviceID)
				} else {
					why := ""
					if d.D.Reason != nil && *d.D.Reason != "" {
						why = " (" + *d.D.Reason + ")"
					}
					emit(lvErr, "설비 %s 끊김%s", d.D.DeviceID, why)
				}
			}
		}
		w.devices = devs
		if c := st.EdgeStatus.Cmd; c != nil && c.Last != nil && c.Last.CommandID != w.lastCmd {
			rc := ""
			lv := lvInfo
			if c.Last.ReasonCode != nil && *c.Last.ReasonCode != "" {
				rc, lv = " "+*c.Last.ReasonCode, lvWarn
			}
			emit(lv, "명령 %s %s%s", short8(c.Last.CommandID), c.Last.Stage, rc)
			w.lastCmd = c.Last.CommandID
		}
	}
	if st.CmdSwitch != w.cmdSwitch {
		emit(lvWarn, "로컬 명령 스위치: %s", tr(switchWord(st.CmdSwitch)))
		w.cmdSwitch = st.CmdSwitch
	}
}

func firstLineOf(s string) string {
	return strings.TrimSpace(strings.SplitN(s, "\n", 2)[0])
}

// ---- 데몬 (iiot-agent run) 이 떠 있는지 ----

// Daemon 은 데몬 프로세스의 상태다. Kind 는 systemd 유닛이면 "systemd", 그냥 띄운 프로세스면 "process".
type Daemon struct {
	Running bool
	Kind    string
	PID     int
}

// findDaemon 은 /proc 에서 `iiot-agent run` 을 찾는다. 외부 명령을 부르지 않는다.
func findDaemon(procDir string) Daemon {
	ents, err := os.ReadDir(procDir)
	if err != nil {
		return Daemon{}
	}
	self := os.Getpid()
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil || pid == self {
			continue
		}
		b, err := os.ReadFile(filepath.Join(procDir, e.Name(), "cmdline"))
		if err != nil || len(b) == 0 {
			continue
		}
		argv := strings.Split(strings.TrimRight(string(b), "\x00"), "\x00")
		if len(argv) < 2 || filepath.Base(argv[0]) != "iiot-agent" {
			continue
		}
		isRun := false
		for _, a := range argv[1:] {
			if a == "run" {
				isRun = true
				break
			}
			if !strings.HasPrefix(a, "-") {
				break
			}
		}
		if !isRun {
			continue
		}
		d := Daemon{Running: true, Kind: "process", PID: pid}
		if cg, err := os.ReadFile(filepath.Join(procDir, e.Name(), "cgroup")); err == nil && strings.Contains(string(cg), "iiot-agent.service") {
			d.Kind = "systemd"
		}
		return d
	}
	return Daemon{}
}

// readHostMetrics 는 데몬이 쓰는 /run/iiot/host-metrics.json 을 읽는다. 없으면 nil.
func readHostMetrics(a *agent.Agent) *agent.HostMetrics {
	b, err := os.ReadFile(a.P.MetricsFile())
	if err != nil {
		return nil
	}
	var m agent.HostMetrics
	if json.Unmarshal(b, &m) != nil || m.Ts == 0 {
		return nil
	}
	return &m
}

func short12(d string) string {
	if d == "" {
		return "-"
	}
	h := strings.TrimPrefix(d, "sha256:")
	if len(h) > 12 {
		return "sha256:" + h[:12] + "…"
	}
	return d
}

func switchWord(v string) string {
	if v == "enabled" {
		return "켜짐"
	}
	return "꺼짐"
}

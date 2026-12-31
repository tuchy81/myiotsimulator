package tui

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/agent"
	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/state"
)

// Stat 은 컨테이너 자원 사용량이다 (docker stats).
type Stat struct {
	CPU string // "3%"
	Mem string // "412M/2G"
}

// Snapshot 은 한 번 그릴 때의 값 전부다. 화면 함수는 이것만 보고 그린다 (시험하기 쉽게).
type Snapshot struct {
	Now        time.Time
	S          *agent.Status
	State      *state.State
	Containers []dockerx.Container
	Stats      map[string]Stat
	Drivers    []agent.DriverInfo
	Config     *edgeconfig.EdgeConfig
	Hist       *history
}

// device 는 수집 영역 한 줄이다.
type device struct {
	Service string
	Driver  string
	Ver     string
	D       agent.EdgeDevice
}

func (s *Snapshot) devices() []device {
	var out []device
	if s.S == nil || s.S.EdgeStatus == nil {
		return out
	}
	for _, c := range s.S.EdgeStatus.Collectors {
		for _, d := range c.Devices {
			out = append(out, device{c.Service, c.Driver, c.DriverVer, d})
		}
	}
	return out
}

func (s *Snapshot) services() []dockerx.Container {
	cs := append([]dockerx.Container{}, s.Containers...)
	order := map[string]int{"uplink": 0, "localbus": 1, "health": 2, "cmd": 3}
	rank := func(n string) int {
		if r, ok := order[n]; ok {
			return r
		}
		return 10
	}
	sort.SliceStable(cs, func(i, j int) bool {
		ri, rj := rank(cs[i].Service), rank(cs[j].Service)
		if ri != rj {
			return ri < rj
		}
		return cs[i].Service < cs[j].Service
	})
	return cs
}

// collect 는 상태 파일·Docker·인증서에서 값을 모은다.
func collect(ctx context.Context, a *agent.Agent, stats map[string]Stat, h *history) *Snapshot {
	s := &Snapshot{Now: a.Now(), Stats: stats, Hist: h}
	s.S, _ = a.Status(ctx)
	s.State, _ = a.LoadState()
	s.Containers, _ = a.Docker.Containers(ctx)
	s.Drivers, _ = a.Drivers(ctx)
	s.Config = a.CurrentEdgeConfig()
	if h != nil {
		h.observe(s)
	}
	return s
}

// readStats 는 docker stats 를 한 번 읽는다 (약 2초 걸린다).
func readStats(ctx context.Context, a *agent.Agent) map[string]Stat {
	out := map[string]Stat{}
	cs, err := a.Docker.Containers(ctx)
	if err != nil || len(cs) == 0 {
		return out
	}
	byName := map[string]string{}
	var names []string
	for _, c := range cs {
		if c.State == "running" {
			byName[c.Name] = c.Service
			names = append(names, c.Name)
		}
	}
	if len(names) == 0 {
		return out
	}
	args := append([]string{"stats", "--no-stream", "--format", "{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}"}, names...)
	b, err := a.Docker.Raw(ctx, args...)
	if err != nil {
		return out
	}
	for _, l := range strings.Split(string(b), "\n") {
		f := strings.Split(strings.TrimSpace(l), "\t")
		if len(f) != 3 {
			continue
		}
		svc, ok := byName[f[0]]
		if !ok {
			continue
		}
		cpu := strings.TrimSpace(f[1])
		if i := strings.Index(cpu, "."); i > 0 && strings.HasSuffix(cpu, "%") {
			cpu = cpu[:i] + "%"
		}
		mem := strings.ReplaceAll(strings.ReplaceAll(strings.ReplaceAll(f[2], "iB", ""), " ", ""), "B", "")
		out[svc] = Stat{CPU: cpu, Mem: mem}
	}
	return out
}

// ---- 이력 (ui 가 떠 있는 동안만 기억한다) ----

type sample struct {
	Ts   time.Time
	Text string
}

type history struct {
	health map[string][]sample // 서비스별 헬스 변화
	usage  map[string][]sample // 서비스별 CPU·메모리
	conn   map[string][]sample // 장치별 연결 변화
	errs   map[string][]sample // 장치별 오류 사유
}

func newHistory() *history {
	return &history{health: map[string][]sample{}, usage: map[string][]sample{}, conn: map[string][]sample{}, errs: map[string][]sample{}}
}

func push(m map[string][]sample, k string, smp sample, n int, onlyChange bool) {
	l := m[k]
	if onlyChange && len(l) > 0 && l[len(l)-1].Text == smp.Text {
		return
	}
	l = append(l, smp)
	if len(l) > n {
		l = l[len(l)-n:]
	}
	m[k] = l
}

func (h *history) observe(s *Snapshot) {
	for _, c := range s.Containers {
		push(h.health, c.Service, sample{s.Now, c.State + "/" + c.Health}, 5, true)
		if st, ok := s.Stats[c.Service]; ok {
			push(h.usage, c.Service, sample{s.Now, st.CPU + " " + st.Mem}, 10, false)
		}
	}
	if s.S != nil && !s.S.EdgeStatusStale {
		for _, d := range s.devices() {
			push(h.conn, d.D.DeviceID, sample{s.Now, connWord(d.D.Connected)}, 10, true)
			if d.D.Reason != nil && *d.D.Reason != "" {
				push(h.errs, d.D.DeviceID, sample{s.Now, *d.D.Reason}, 5, true)
			}
		}
	}
}

// ---- 표기 도우미 ----

func connWord(b bool) string {
	if b {
		return "연결"
	}
	return "끊김"
}

func dot(p painter, b bool) string {
	if b {
		return p.c(green, "●") + " " + p.status("연결")
	}
	return p.c(red, "○") + " " + p.status("끊김")
}

func ago(now time.Time, ts *int64) string {
	if ts == nil || *ts == 0 {
		return "-"
	}
	d := now.Sub(time.UnixMilli(*ts))
	switch {
	case d < 0:
		return "방금"
	case d < 10*time.Second:
		return fmt.Sprintf("%.1f초 전", d.Seconds())
	case d < time.Minute:
		return fmt.Sprintf("%d초 전", int(d.Seconds()))
	case d < time.Hour:
		return fmt.Sprintf("%d분 전", int(d.Minutes()))
	}
	return fmt.Sprintf("%d시간 전", int(d.Hours()))
}

func until(now, t time.Time) string {
	d := t.Sub(now)
	if d <= 0 {
		return "곧"
	}
	if d < time.Minute {
		return fmt.Sprintf("%d초 뒤", int(d.Seconds()))
	}
	return fmt.Sprintf("%d분 %d초 뒤", int(d.Minutes()), int(d.Seconds())%60)
}

func short7(d string) string {
	d = strings.TrimPrefix(d, "sha256:")
	if len(d) > 7 {
		return d[:7]
	}
	if d == "" {
		return "-"
	}
	return d
}

func shortSerial(s string) string {
	p := strings.Split(s, ":")
	if len(p) <= 4 {
		return s
	}
	return p[0] + ":" + p[1] + ":…:" + p[len(p)-1]
}

func syncWord(r string) string {
	switch r {
	case "ok":
		return "성공"
	case "no_change":
		return "성공 (변경 없음)"
	case "rolled_back":
		return "실패 (롤백)"
	case "partial":
		return "일부 (드라이버 롤백)"
	case "failed":
		return "실패"
	}
	return r
}

func staleAge(s *Snapshot) string {
	if s.S == nil || s.S.EdgeStatus == nil {
		return "edge-status.json 없음"
	}
	return fmt.Sprintf("edge-status.json 이 %d초 동안 갱신되지 않음", int(s.Now.Sub(time.UnixMilli(s.S.EdgeStatus.Ts)).Seconds()))
}

// ---- 홈 화면 ----

// view 는 지금 보고 있는 화면과 선택이다.
type view struct {
	screen  string // home, service, device, cert, sync, logs, help
	area    int    // 0 수집, 1 서비스, 2 인증서, 3 동기화
	devSel  int
	svcSel  int
	target  string // 상세·로그 대상 (서비스 이름 또는 장치 ID)
	message string
}

const (
	areaDevices = iota
	areaServices
	areaCert
	areaSync
	areaCount
)

// footerKeys 는 맨 아래 줄이다. 변경 조작(s, r, x)은 root 일 때만 보인다 (S2-34).
func footerKeys(root bool, screen string) string {
	switch screen {
	case "home":
		if root {
			return " ↑↓ 이동 Tab 영역 Enter 상세 s 동기화 r 갱신 x 재시작 l 로그 ? 도움말 q 종료"
		}
		return " ↑↓ 이동 Tab 영역 Enter 상세 l 로그 d 진단 ? 도움말 q 종료 (조회 전용)"
	case "service":
		if root {
			return " Esc 뒤로  l 로그 따라가기  x 재시작  q 종료"
		}
		return " Esc 뒤로  l 로그 따라가기  q 종료"
	}
	return " Esc 뒤로  q 종료"
}

// renderHome 은 홈 화면이다. w×h 에 맞춘다 (80×24 에서 잘리지 않는다, MUST).
func renderHome(s *Snapshot, v *view, root bool, w, h int, p painter) []string {
	var lines []string
	add := func(l string) { lines = append(lines, Fit(l, w)) }
	st := s.S
	if st == nil {
		st = &agent.Status{State: state.Unenrolled}
	}
	group := ""
	if st.Cert != nil && st.Cert.OU != "" {
		group = " @ " + st.Cert.OU
	}
	left := " IREX 엣지  " + st.EdgeNodeID + group
	right := p.status(string(st.State)) + "   " + s.Now.Format("15:04:05")
	add(left + strings.Repeat(" ", max(1, w-Width(left)-Width(right)-1)) + right)
	ring := st.Ring
	if ring == "" {
		ring = "-"
	}
	add(fmt.Sprintf(" 에이전트 %s · 번들 %s %s (%s) · 설정 (%s) · 시각 오차 %+dms", st.AgentVersion, ring, orDash(st.BundleVersion),
		short7(st.DeployRev), short7(st.ConfigRev), st.ClockOffsetMs))

	services := s.services()
	devs := s.devices()
	// 고정 줄: 머리 2, 수집 2(구분선·열 제목), 업링크 2, 서비스 구분선 1, 인증서·동기화 4, 키 1 = 12. 나머지를 장치·서비스가 나눈다
	free := max(2, h-12)
	svcRows := max(1, min(len(services), free-1))
	devRows := max(1, free-svcRows)

	mark := func(area int, title string) string {
		if v.area == area {
			return p.c(bold, "▶"+title)
		}
		return title
	}
	add(Rule(mark(areaDevices, "수집"), w))
	stale := st.EdgeStatusStale || st.EdgeStatus == nil
	if stale {
		// 오래된 값을 정상처럼 보여 주지 않는다 (아키텍처 §6.9 MUST)
		add("  " + p.status(agent.StaleText) + "  (" + staleAge(s) + ")")
		for i := 0; i < devRows; i++ {
			add("")
		}
	} else {
		add("  " + Pad("장치", 10) + Pad("드라이버", 10) + Pad("연결", 8) + Pad("마지막 수집", 13) + Pad("태그(GOOD/전체)", 17) + Pad("건/초", 8) + "오류")
		start := 0
		if v.devSel >= devRows {
			start = v.devSel - devRows + 1
		}
		shown := 0
		for i := start; i < len(devs) && shown < devRows; i++ {
			d := devs[i]
			cur := "  "
			if v.area == areaDevices && i == v.devSel {
				cur = "> "
			}
			add(cur + Pad(d.D.DeviceID, 10) + Pad(d.Driver, 10) + Pad(dot(p, d.D.Connected), 8) + Pad(ago(s.Now, d.D.LastCollectTs), 13) +
				Pad(fmt.Sprintf("%d/%d", d.D.TagsGood, d.D.Tags), 17) + Pad(fmt.Sprintf("%.1f", d.D.RatePerSec), 8) + fmt.Sprint(d.D.ErrCnt))
			shown++
		}
		if len(devs) == 0 {
			add("  (수집 장치 없음)")
			shown++
		}
		for ; shown < devRows; shown++ {
			add("")
		}
	}
	add(Rule("업링크·저널", w))
	if stale || st.EdgeStatus.Uplink == nil {
		add("  " + p.status(agent.StaleText))
	} else {
		u := st.EdgeStatus.Uplink
		hs := "offline"
		if u.HostStateOnline {
			hs = "online"
		}
		mode := ""
		if u.UplinkMode != "" && u.UplinkMode != "NORMAL" {
			mode = "   모드 " + p.status(u.UplinkMode)
		}
		add(fmt.Sprintf("  브로커 %s  호스트 STATE %s  저널 %s  밀린 행 %d  잔여 %.1fh  삭제 %d%s", dot(p, u.BrokerConnected), p.status(hs),
			p.status(orDash(u.JournalState)), u.BacklogRows, u.BufferRemainH, u.DroppedTotal, mode))
	}
	add(Rule(mark(areaServices, "서비스"), w))
	start := 0
	if v.svcSel >= svcRows {
		start = v.svcSel - svcRows + 1
	}
	shown := 0
	for i := start; i < len(services) && shown < svcRows; i++ {
		c := services[i]
		cur := "  "
		if v.area == areaServices && i == v.svcSel {
			cur = "> "
		}
		stt := s.Stats[c.Service]
		add(cur + Pad(c.Service, 19) + Pad(p.status(c.State), 10) + Pad(p.status(c.Health), 10) + Pad(fmt.Sprintf("재시작 %d", c.Restarts+restartsBy(s, c.Service)), 10) +
			Pad("CPU "+PadL(orDash(stt.CPU), 4), 10) + "메모리 " + orDash(stt.Mem))
		shown++
	}
	if len(services) == 0 {
		add("  (컨테이너 없음)")
	}
	// 인증서 · 동기화 두 칸
	half := w / 2
	add(Fit(Rule(mark(areaCert, "인증서"), half-1), half) + Rule(mark(areaSync, "동기화"), w-half))
	var cl, sl [3]string
	if c := st.Cert; c != nil {
		cl[0] = "  CN " + c.CN + "  OU " + c.OU
		cl[1] = fmt.Sprintf("  만료 %s (잔여 %d일)", c.NotAfter[:min(10, len(c.NotAfter))], c.DaysLeft)
		cl[2] = "  일련번호 " + shortSerial(c.Serial)
	} else {
		cl[0] = "  인증서 없음 (등록 전)"
	}
	if ls := st.LastSync; ls != nil {
		sl[0] = "마지막 " + time.UnixMilli(ls.EndTs).Format("15:04:05") + " " + p.status(firstWord(syncWord(ls.Result))) + restWords(syncWord(ls.Result))
	} else {
		sl[0] = "마지막 동기화 없음"
	}
	if st.NextAutoSyncTs > 0 {
		sl[1] = "다음 자동 실행 " + until(s.Now, time.UnixMilli(st.NextAutoSyncTs))
	}
	if st.FailedCount+st.RejectedCount > 0 {
		sl[1] += fmt.Sprintf("  실패·거부 %d", st.FailedCount+st.RejectedCount)
	}
	sw := map[string]string{"enabled": "켜짐", "disabled": "꺼짐"}[st.CmdSwitch]
	sl[2] = "명령 스위치 " + p.status(orDash(sw))
	for i := 0; i < 3; i++ {
		add(Fit(cl[i], half) + " " + sl[i])
	}
	foot := footerKeys(root, "home")
	if v.message != "" {
		foot = " " + v.message
	}
	add(p.c(dim, foot))
	for len(lines) < h {
		lines = append(lines, Fit("", w))
	}
	if len(lines) > h {
		lines = lines[:h]
	}
	return lines
}

func restartsBy(s *Snapshot, svc string) int {
	if s.State == nil {
		return 0
	}
	return s.State.AgentRestarts[svc]
}

func boolInt(b bool) int {
	if b {
		return 1
	}
	return 0
}

func orDash(s string) string {
	if s == "" {
		return "-"
	}
	return s
}

func firstWord(s string) string { return strings.SplitN(s, " ", 2)[0] }
func restWords(s string) string {
	p := strings.SplitN(s, " ", 2)
	if len(p) == 2 {
		return " " + p[1]
	}
	return ""
}

// ---- 상세 화면 ----

func (s *Snapshot) container(svc string) *dockerx.Container {
	for i := range s.Containers {
		if s.Containers[i].Service == svc {
			return &s.Containers[i]
		}
	}
	return nil
}

func renderService(s *Snapshot, svc string, logs []string, root bool, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.c(bold, " 서비스 "+svc) + "   " + s.Now.Format("15:04:05"))
	add(Rule("", w))
	c := s.container(svc)
	if c == nil {
		add("  컨테이너 없음")
	} else {
		add("  상태 " + p.status(c.State) + " / " + p.status(c.Health) + fmt.Sprintf("   재시작 %d", c.Restarts+restartsBy(s, svc)))
		add("  이미지 " + orDash(c.Image))
		if !c.StartedAt.IsZero() {
			add("  시작 " + c.StartedAt.Local().Format("2006-01-02 15:04:05"))
		}
	}
	if hs := s.Hist.health[svc]; len(hs) > 0 {
		var x []string
		for _, e := range hs {
			x = append(x, e.Ts.Format("15:04:05")+" "+e.Text)
		}
		add("  헬스 이력 " + strings.Join(x, " · "))
	}
	if us := s.Hist.usage[svc]; len(us) > 0 {
		var x []string
		for _, e := range us {
			x = append(x, e.Text)
		}
		add("  CPU·메모리 추이 " + strings.Join(x, " → "))
	}
	for _, x := range serviceMetrics(s, svc, p) {
		add("  " + x)
	}
	add(Rule("최근 로그", w))
	room := h - len(l) - 1
	if len(logs) > room {
		logs = logs[len(logs)-room:]
	}
	for _, x := range logs {
		add(" " + x)
	}
	for len(l) < h-1 {
		add("")
	}
	add(p.c(dim, footerKeys(root, "service")))
	return l[:min(len(l), h)]
}

// serviceMetrics 는 서비스별 지표다 (B14 (8) 표). 값은 edge-status.json 에서 온다.
func serviceMetrics(s *Snapshot, svc string, p painter) []string {
	st := s.S
	if st == nil {
		return nil
	}
	stale := st.EdgeStatusStale || st.EdgeStatus == nil
	if stale && (svc == "uplink" || svc == "cmd" || svc == "health" || strings.HasPrefix(svc, "collector-")) {
		return []string{p.status(agent.StaleText) + " (" + staleAge(s) + ")"}
	}
	var out []string
	switch {
	case svc == "uplink" && st.EdgeStatus.Uplink != nil:
		u := st.EdgeStatus.Uplink
		out = append(out, fmt.Sprintf("브로커 %s (%s)  저널 %s  모드 %s", connWord(u.BrokerConnected), brokerOf(s), p.status(orDash(u.JournalState)), orDash(u.UplinkMode)))
		out = append(out, fmt.Sprintf("밀린 행 %d  가장 오래된 %d초  버퍼 %.1fMB  잔여 %.1fh  초당 전송 %.1f  삭제 %d", u.BacklogRows, u.OldestAgeS,
			float64(u.BufferBytes)/1e6, u.BufferRemainH, u.SentPerSec, u.DroppedTotal))
		if u.JournalUnacked != nil {
			out = append(out, fmt.Sprintf("미확인 %d  마지막 전송 %s", *u.JournalUnacked, ago(s.Now, u.LastSentTs)))
		}
	case strings.HasPrefix(svc, "collector-"):
		name := strings.TrimPrefix(svc, "collector-")
		for _, d := range s.Drivers {
			if d.Name == name {
				out = append(out, fmt.Sprintf("드라이버 팩 %s %s (%s)  검수 %s  권한 %s", d.Name, d.Version, short7(d.Digest), orDash(d.Review), strings.Join(d.Caps, ",")))
			}
		}
		for _, c := range st.EdgeStatus.Collectors {
			if c.Service != svc {
				continue
			}
			for _, d := range c.Devices {
				out = append(out, fmt.Sprintf("%-10s %s  %.1f건/초  오류 %d  태그 %d/%d", d.DeviceID, connWord(d.Connected), d.RatePerSec, d.ErrCnt, d.TagsGood, d.Tags))
			}
		}
	case svc == "cmd" && st.EdgeStatus.Cmd != nil:
		c := st.EdgeStatus.Cmd
		out = append(out, fmt.Sprintf("로컬 스위치 %s  받음 %d  검증 %d  거부 %d", map[bool]string{true: "켜짐", false: "꺼짐"}[c.LocalEnabled], c.Received, c.Verified, c.Rejected))
		if c.Last != nil {
			rc := ""
			if c.Last.ReasonCode != nil {
				rc = " " + *c.Last.ReasonCode
			}
			out = append(out, fmt.Sprintf("최근 명령 %s %s%s (%s)", short8(c.Last.CommandID), c.Last.Stage, rc, ago(s.Now, &c.Last.Ts)))
		}
	case svc == "health" && st.EdgeStatus.Health != nil:
		hh := st.EdgeStatus.Health
		sv := "-"
		if hh.ShadowVersion != nil {
			sv = fmt.Sprint(*hh.ShadowVersion)
		}
		out = append(out, "마지막 sys 발행 "+ago(s.Now, hh.LastSysTs)+"  섀도 버전 "+sv)
	case svc == "localbus":
		out = append(out, "접속 클라이언트·큐 적재·폐기 수: 상태 파일에 없음 (localbus 지표는 C05 가 아직 내리지 않는다)")
	}
	return out
}

func brokerOf(s *Snapshot) string {
	if s.Config != nil {
		return s.Config.BrokerURL
	}
	return "-"
}

func short8(s string) string {
	if len(s) > 8 {
		return s[:8]
	}
	return s
}

func renderDevice(s *Snapshot, id string, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.c(bold, " 장치 "+id) + "   " + s.Now.Format("15:04:05"))
	add(Rule("", w))
	if s.Config != nil {
		for _, d := range s.Config.Devices {
			if d.DeviceID != id {
				continue
			}
			ep := ""
			switch {
			case d.Endpoint != nil:
				ep = *d.Endpoint
			case d.Host != nil:
				ep = *d.Host
				if d.Port != nil {
					ep += fmt.Sprintf(":%d", *d.Port)
				}
			case d.BrokerURL != nil:
				ep = *d.BrokerURL
			}
			sc := "-"
			if d.ScanIntervalMs != nil {
				sc = fmt.Sprintf("%dms", *d.ScanIntervalMs)
			}
			add("  드라이버 " + d.Connector + "   엔드포인트 " + orDash(ep) + "   수집 주기 " + sc)
			var tags []string
			for _, t := range d.Tags {
				tags = append(tags, t.Tag)
			}
			add("  태그 " + strings.Join(tags, ", "))
		}
	}
	if s.S == nil || s.S.EdgeStatusStale || s.S.EdgeStatus == nil {
		add("  " + p.status(agent.StaleText) + " (" + staleAge(s) + ")")
	} else {
		for _, d := range s.devices() {
			if d.D.DeviceID != id {
				continue
			}
			add(fmt.Sprintf("  연결 %s   마지막 수집 %s   태그 품질 GOOD %d / 전체 %d   %.1f건/초   오류 %d", dot(p, d.D.Connected), ago(s.Now, d.D.LastCollectTs),
				d.D.TagsGood, d.D.Tags, d.D.RatePerSec, d.D.ErrCnt))
			if d.D.Reason != nil {
				add("  최근 사유 " + *d.D.Reason)
			}
		}
	}
	add(Rule("연결 이력 (ui 실행 중)", w))
	for _, e := range s.Hist.conn[id] {
		add("  " + e.Ts.Format("15:04:05") + " " + p.status(e.Text))
	}
	add(Rule("최근 오류 사유", w))
	for _, e := range s.Hist.errs[id] {
		add("  " + e.Ts.Format("15:04:05") + " " + e.Text)
	}
	for len(l) < h-1 {
		add("")
	}
	add(p.c(dim, footerKeys(false, "detail")))
	return l[:min(len(l), h)]
}

func renderCert(s *Snapshot, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.c(bold, " 인증서") + "   " + s.Now.Format("15:04:05"))
	add(Rule("", w))
	if s.S == nil || s.S.Cert == nil {
		add("  인증서 없음")
	} else {
		for _, x := range strings.Split(strings.TrimRight(s.S.Cert.Text(), "\n"), "\n") {
			add("  " + x)
		}
	}
	add(Rule("갱신 이력", w))
	if s.State != nil {
		for i := len(s.State.RenewHistory) - 1; i >= 0; i-- {
			r := s.State.RenewHistory[i]
			add(fmt.Sprintf("  %s %-7s %-12s %s %s", time.UnixMilli(r.Ts).Format("01-02 15:04:05"), r.Trigger, r.Result, r.Serial, r.Message))
		}
	}
	for len(l) < h-1 {
		add("")
	}
	add(p.c(dim, footerKeys(false, "detail")))
	return l[:min(len(l), h)]
}

func renderSync(s *Snapshot, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.c(bold, " 동기화") + "   " + s.Now.Format("15:04:05"))
	add(Rule("현재 조합", w))
	if st := s.State; st != nil {
		add("  번들 " + orDash(st.DeployRev))
		add("  설정 " + orDash(st.ConfigRev))
		for _, n := range st.Drivers.Names() {
			add("  드라이버 " + n + " " + st.Drivers.Get(n))
		}
		if st.Pending != nil {
			add("  대기 " + st.Pending.Key())
		}
		for _, f := range st.Failed {
			add("  " + p.status("실패") + " " + short7(strings.Split(f, "|")[0]) + " (번들|설정 조합)")
		}
		for _, f := range st.FailedDrivers {
			add("  " + p.status("실패") + " 드라이버 " + f)
		}
		for d, why := range st.Rejected {
			add("  거부 번들 " + short7(d) + " " + why)
		}
		for d, why := range st.RejectedDrivers {
			add("  거부 드라이버 " + short7(d) + " " + why)
		}
		add(Rule("최근 10회", w))
		for i := len(st.SyncHistory) - 1; i >= 0; i-- {
			r := st.SyncHistory[i]
			add(fmt.Sprintf("  %s %-6s %s  %s", time.UnixMilli(r.EndTs).Format("01-02 15:04:05"), r.Trigger, syncWord(r.Result), r.Summary))
		}
	}
	for len(l) < h-1 {
		add("")
	}
	add(p.c(dim, footerKeys(false, "detail")))
	return l[:min(len(l), h)]
}

func renderLogs(title string, logs []string, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.c(bold, " 로그 "+title) + "  (2초마다 다시 읽는다)")
	add(Rule("", w))
	room := h - 3
	if len(logs) > room {
		logs = logs[len(logs)-room:]
	}
	for _, x := range logs {
		add(" " + x)
	}
	for len(l) < h-1 {
		add("")
	}
	add(p.c(dim, " Esc 뒤로  q 종료"))
	return l[:min(len(l), h)]
}

func renderHelp(root bool, w, h int, p painter) []string {
	rows := []string{
		p.c(bold, " 도움말"),
		Rule("", w),
		"  ↑ ↓      목록 안 이동 (수집 장치, 서비스)",
		"  Tab      영역 전환: 수집 → 서비스 → 인증서 → 동기화",
		"  Enter    선택한 장치·서비스·인증서·동기화의 상세",
		"  Esc      뒤로",
		"  l        로그 (서비스 영역이면 그 서비스, 아니면 에이전트)",
		"  d        진단 파일 만들기 (꾸러미·토큰·키는 넣지 않는다)",
	}
	if root {
		rows = append(rows,
			"  s        지금 동기화 (y/N 확인, 단계별 진행 표시)",
			"  r        인증서 지금 갱신 (y/N 확인, 엣지당 1시간 3회 제한)",
			"  x        선택한 서비스 재시작 (서비스 이름 입력. cmd 는 경고를 한 번 더)")
	} else {
		rows = append(rows, "  s r x    변경 조작은 root 권한(sudo)으로 실행했을 때만 보인다")
	}
	rows = append(rows, "  q        종료", "", "  상태 파일이 15초 넘게 갱신되지 않으면 수집·업링크 값 대신 '상태 정보 지연' 을 표시한다.",
		"  변경 조작은 /var/log/iiot-agent-audit.log 에 남는다.")
	var l []string
	for _, r := range rows {
		l = append(l, Fit(r, w))
	}
	for len(l) < h-1 {
		l = append(l, Fit("", w))
	}
	l = append(l, Fit(p.c(dim, " Esc 뒤로  q 종료"), w))
	return l[:min(len(l), h)]
}

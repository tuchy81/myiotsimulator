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
	CmdLinks   []agent.CmdLinkInfo
	Config     *edgeconfig.EdgeConfig
	Hist       *history
	Host       *agent.HostMetrics // 데몬이 쓴 호스트 지표. 없으면 nil
	Daemon     Daemon
	JournalDir string
	Events     []event // 홈 화면 이벤트 칸 (ui 실행 중에만)
}

// device 는 수집 설비 하나다.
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
	s.CmdLinks, _ = a.CmdLinks(ctx)
	s.Config = a.CurrentEdgeConfig()
	s.Host = readHostMetrics(a)
	s.Daemon = findDaemon("/proc")
	s.JournalDir = a.P.JournalDir()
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
			push(h.conn, d.D.DeviceID, sample{s.Now, connWord(d.D.Connected)}, 5, true)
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

func (p painter) agoD(d time.Duration) string {
	switch {
	case d < 0:
		return p.t("방금")
	case d < 10*time.Second:
		return p.f("%.1f초 전", d.Seconds())
	case d < time.Minute:
		return p.f("%d초 전", int(d.Seconds()))
	case d < time.Hour:
		return p.f("%d분 전", int(d.Minutes()))
	case d < 48*time.Hour:
		return p.f("%d시간 전", int(d.Hours()))
	}
	return p.f("%d일 전", int(d.Hours()/24))
}

func (p painter) ago(now time.Time, ts *int64) string {
	if ts == nil || *ts == 0 {
		return "-"
	}
	return p.agoD(now.Sub(time.UnixMilli(*ts)))
}

func (p painter) until(now, t time.Time) string {
	d := t.Sub(now)
	if d <= 0 {
		return p.t("곧")
	}
	if d < time.Minute {
		return p.f("%d초 뒤", int(d.Seconds()))
	}
	return p.f("%d분 %d초 뒤", int(d.Minutes()), int(d.Seconds())%60)
}

// shortDur 는 주기 표기다: 300 → "5m", 90 → "90s".
func shortDur(sec int64) string {
	switch {
	case sec <= 0:
		return "-"
	case sec%3600 == 0:
		return fmt.Sprintf("%dh", sec/3600)
	case sec%60 == 0:
		return fmt.Sprintf("%dm", sec/60)
	}
	return fmt.Sprintf("%ds", sec)
}

func humanBytes(n int64) string {
	switch {
	case n >= 1<<30:
		return fmt.Sprintf("%.1fGB", float64(n)/(1<<30))
	case n >= 1<<20:
		return fmt.Sprintf("%.1fMB", float64(n)/(1<<20))
	case n >= 1<<10:
		return fmt.Sprintf("%.1fKB", float64(n)/(1<<10))
	}
	return fmt.Sprintf("%dB", n)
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
	case "busy":
		return "건너뜀 (다른 작업 중)"
	}
	return r
}

// syncText 는 동기화 결과를 색과 언어에 맞춰 쓴다 (첫 낱말에만 색).
func (p painter) syncText(r string) string {
	w := syncWord(r)
	return p.status(firstWord(w)) + strings.TrimPrefix(p.t(w), p.t(firstWord(w)))
}

func (p painter) staleAge(s *Snapshot) string {
	if s.S == nil || s.S.EdgeStatus == nil {
		return p.t("edge-status.json 없음")
	}
	return p.f("edge-status.json 이 %d초 동안 갱신되지 않음", int(s.Now.Sub(time.UnixMilli(s.S.EdgeStatus.Ts)).Seconds()))
}

func (p painter) pct(v float64, warn, bad float64) string {
	t := fmt.Sprintf("%.1f%%", v)
	switch {
	case v >= bad:
		return p.c(red, t)
	case v >= warn:
		return p.c(yellow, t)
	}
	return t
}

// ---- 화면 상태와 키 막대 ----

// view 는 지금 보고 있는 화면과 선택이다.
type view struct {
	screen  string // home, service, cert, sync, journal, cmd, logs, help
	svcSel  int
	target  string // 상세·로그 대상 서비스 이름. 로그 화면에서 "" 이면 에이전트
	back    string // 로그 화면에서 Esc 로 돌아갈 화면
	message string
}

type keyItem struct{ key, label string }

// homeKeys 는 홈 화면 키 막대다. 변경 조작(롤백, 재시작)은 root 일 때만 보인다 (S2-34).
func homeKeys(root bool, p painter) []keyItem {
	k := []keyItem{{"↑↓", "선택"}, {"Enter", "상세"}, {"s", "동기화"}}
	if root {
		k = append(k, keyItem{"b", "롤백"})
	}
	k = append(k, keyItem{"n", "인증서"})
	if root {
		k = append(k, keyItem{"r", "재시작"})
	}
	other := "English"
	if p.lang == "en" {
		other = "한국어"
	}
	return append(k, keyItem{"l", "로그"}, keyItem{"u", "저널"}, keyItem{"c", "명령"}, keyItem{"a", "에이전트로그"}, keyItem{"d", "진단"},
		keyItem{"L", other}, keyItem{"q", "끝내기"})
}

// screenKeys 는 상세 화면의 키 막대다.
func screenKeys(screen string, root bool) []keyItem {
	var k []keyItem
	switch screen {
	case "service":
		k = append(k, keyItem{"l", "로그"})
		if root {
			k = append(k, keyItem{"r", "재시작"})
		}
	case "sync":
		if root {
			k = append(k, keyItem{"s", "지금 동기화"}, keyItem{"b", "롤백"})
		}
	case "cert":
		if root {
			k = append(k, keyItem{"r", "지금 갱신"})
		}
	case "cmd":
		if root {
			k = append(k, keyItem{"t", "스위치 켜기/끄기"})
		}
	}
	return append(k, keyItem{"Esc", "뒤로"}, keyItem{"q", "끝내기"})
}

// keyBar 는 "[키]이름" 을 폭에 맞춰 줄로 나눈다. tail 은 맨 끝에 붙는 안내다 (조회 전용 등).
func keyBar(items []keyItem, tail string, w int, p painter) []string {
	var lines []string
	cur, cw := "", 0
	put := func(plain, shown string) {
		n := Width(plain) + 1
		if cw > 0 && cw+n-1 > w {
			lines = append(lines, Fit(strings.TrimRight(cur, " "), w))
			cur, cw = "", 0
		}
		cur += shown + " "
		cw += n
	}
	for _, it := range items {
		label := p.t(it.label)
		put("["+it.key+"]"+label, "["+it.key+"]"+p.c(invert, label))
	}
	if tail != "" {
		put(p.t(tail), p.c(dim, p.t(tail)))
	}
	return append(lines, Fit(strings.TrimRight(cur, " "), w))
}

func (p painter) rule(title string, w int) string {
	if title == "" {
		return p.c(cyan, Rule("", w))
	}
	t := "─ " + title + " "
	return p.c(cyan, "─ ") + p.c(bold, title) + " " + p.c(cyan, strings.Repeat("─", max(0, w-Width(t))))
}

// titleBar 는 맨 위 파란 줄이다: 왼쪽 제목, 오른쪽 시각.
func (p painter) titleBar(left string, now time.Time, w int) string {
	right := now.Format("15:04:05")
	left = Trunc(left, max(1, w-Width(right)-2))
	left = strings.TrimRight(left, " ")
	line := left + strings.Repeat(" ", max(1, w-Width(left)-Width(right))) + right
	return p.c(banner, Fit(line, w))
}

func finish(l []string, keys []string, w, h int) []string {
	room := max(0, h-len(keys))
	if len(l) > room {
		l = l[:room]
	}
	for len(l) < room {
		l = append(l, Fit("", w))
	}
	l = append(l, keys...)
	return l[:min(len(l), h)]
}

// ---- 홈 화면 ----

// equipOf 는 컨테이너 표의 "설비" 칸이다: 수집 서비스가 맡은 설비. 끊긴 설비는 표시한다.
func equipOf(s *Snapshot, svc string, p painter) string {
	if !strings.HasPrefix(svc, "collector-") {
		return "-"
	}
	var out []string
	seen := map[string]bool{}
	if s.S != nil && s.S.EdgeStatus != nil && !s.S.EdgeStatusStale {
		for _, d := range s.devices() {
			if d.Service != svc {
				continue
			}
			seen[d.D.DeviceID] = true
			if d.D.Connected {
				out = append(out, d.D.DeviceID)
			} else {
				out = append(out, d.D.DeviceID+"("+p.status("끊김")+")")
			}
		}
	}
	if s.Config != nil {
		for _, d := range s.Config.DevicesOf(strings.TrimPrefix(svc, "collector-")) {
			if !seen[d.DeviceID] {
				out = append(out, d.DeviceID)
			}
		}
	}
	if len(out) == 0 {
		return "-"
	}
	return strings.Join(out, ", ")
}

const labelW = 13

// renderHome 은 홈 화면이다: 에이전트, 호스트, 컨테이너, 이벤트, 키 막대. w×h 에 맞춘다 (80×24 에서 잘리지 않는다, MUST).
func renderHome(s *Snapshot, v *view, root bool, w, h int, p painter) []string {
	var lines []string
	add := func(l string) { lines = append(lines, Fit(l, w)) }
	kv := func(label, val string) { add(" " + Pad(p.t(label), labelW) + val) }
	st := s.S
	if st == nil {
		st = &agent.Status{State: state.Unenrolled}
	}
	edge := orDash(st.EdgeNodeID)
	group := ""
	if st.Cert != nil && st.Cert.OU != "" {
		group = " @ " + st.Cert.OU
	}
	ver := p.f("에이전트 %s", st.AgentVersion)
	if st.Dev {
		ver += " dev"
	}
	// 좁으면 사이트(@ OU), 그다음 "(C15)" 를 뺀다
	name := p.t("IoT 엣지 관리 화면 (C15)")
	title := " " + name + " | " + edge + group + " | " + ver
	for _, alt := range []string{" " + name + " | " + edge + " | " + ver, " " + strings.TrimSuffix(name, " (C15)") + " | " + edge + " | " + ver} {
		if Width(title)+10 > w {
			title = alt
		}
	}
	add(p.titleBar(title, s.Now, w))

	// 에이전트
	add(p.rule(p.t("에이전트"), w))
	stLine := p.status(string(st.State))
	switch {
	case len(st.DegradedReasons) > 0:
		stLine += "  " + strings.Join(st.DegradedReasons, ", ")
	case st.InvalidConfig != "":
		stLine += "  " + p.f("설정 거부 %s", short12(st.InvalidConfig)) + " " + st.InvalidConfigReason
	}
	if n := st.FailedCount + st.RejectedCount; n > 0 {
		stLine += "  " + p.c(yellow, p.f("실패·거부 %d", n))
	}
	kv("상태", stLine)
	if s.Daemon.Running {
		kv("데몬", p.status("실행 중")+"  ["+s.Daemon.Kind+"]")
	} else {
		kv("데몬", p.status("중지")+"  "+p.t("(자동 동기화·헬스 감시가 돌지 않는다)"))
	}
	rel := short12(st.DeployRev)
	if st.BundleVersion != "" && w >= 96 {
		rel = st.BundleVersion + " " + rel
	}
	kv("릴리스", rel+"   "+p.t("설정")+" "+short12(st.ConfigRev)+"   "+p.t("링")+" "+orDash(st.Ring))
	if c := st.Cert; c != nil {
		left := p.f("%d일 남음", c.DaysLeft)
		switch {
		case c.DaysLeft <= 7:
			left = p.c(red, left)
		case c.DaysLeft <= 30:
			left = p.c(yellow, left)
		}
		left += " " + p.f("(%s 까지)", c.NotAfter[:min(10, len(c.NotAfter))])
		if st.CertRenewFailures > 0 {
			left += "  " + p.c(red, p.f("갱신 실패 %d회", st.CertRenewFailures))
		}
		kv("인증서", left)
	} else {
		kv("인증서", p.c(red, p.t("없음 (등록 전)")))
	}
	if ls := st.LastSync; ls != nil {
		x := p.ago(s.Now, &ls.EndTs) + " " + p.syncText(ls.Result)
		if st.NextAutoSyncTs > 0 {
			x += " · " + p.f("다음 %s", p.until(s.Now, time.UnixMilli(st.NextAutoSyncTs)))
		}
		kv("동기화", x+" "+p.f("(주기 %s)", shortDur(st.SyncIntervalS)))
	} else {
		kv("동기화", p.t("기록 없음"))
	}
	if la := st.LastApply; la != nil {
		x := p.status(la.Result) + " " + time.UnixMilli(la.Ts).Format("01-02 15:04") + " " + short12(la.Pair.DeployRev)
		if la.Result != "ok" && la.Message != "" {
			x += "  " + la.Message
		}
		kv("마지막 적용", x)
	} else {
		kv("마지막 적용", "-")
	}
	stale := st.EdgeStatusStale || st.EdgeStatus == nil
	switch {
	case stale:
		// 오래된 값을 정상처럼 보여 주지 않는다 (아키텍처 §6.9 MUST)
		kv("저널", p.status(agent.StaleText)+"  ("+p.staleAge(s)+")")
	case st.EdgeStatus.Uplink == nil:
		kv("저널", p.t("uplink 정보 없음"))
	default:
		u := st.EdgeStatus.Uplink
		x := p.status(orDash(u.JournalState)) + "   " + p.t("브로커") + " " + p.status(connWord(u.BrokerConnected)) + "   " +
			p.f("미전송 %d (%s)", u.BacklogRows, humanBytes(u.BufferBytes)) + "   "
		drop := p.f("버림 %d", u.DroppedTotal)
		if u.DroppedTotal > 0 {
			drop = p.c(red, drop)
		}
		x += drop
		if u.UplinkMode != "" && u.UplinkMode != "NORMAL" && u.UplinkMode != "S0" {
			x += "   " + p.t("모드") + " " + p.status(u.UplinkMode)
		}
		if hint := "   [u] " + p.t("자세히"); 1+labelW+Width(x)+Width(hint) <= w {
			x += p.c(dim, hint)
		}
		kv("저널", x)
	}
	kv("레지스트리", orDash(st.Registry)+"   RA "+orDash(st.RA))

	// 호스트
	add(p.rule(p.t("호스트"), w))
	if m := s.Host; m != nil {
		add(" CPU " + p.pct(m.CPUPct, 80, 95) + "   " + p.t("메모리") + " " + p.pct(m.MemPct, 80, 95) + "   " + p.t("디스크") + " / " +
			p.pct(m.Disk.RootPct, 80, 90) + "   " + p.t("저널 파티션") + " " + p.pct(m.Disk.BufferPct, 80, 90))
		off := fmt.Sprintf("%dms", m.ClockOffsetMs)
		if m.ClockOffsetMs > 1000 || m.ClockOffsetMs < -1000 {
			off = p.c(yellow, off)
		}
		age := p.ago(s.Now, &m.Ts)
		if s.Now.Sub(time.UnixMilli(m.Ts)) > 2*time.Minute {
			age = p.c(red, age)
		}
		add(" " + p.t("시각 차이") + " " + off + "   Docker " + orDash(m.DockerVer) + "   " + p.t("지표") + " " + age)
	} else {
		add(" " + p.c(yellow, p.t("호스트 지표 없음")) + "  " + p.t("(데몬이 host-metrics.json 을 아직 쓰지 않았다)"))
		add(" " + p.t("시각 차이") + fmt.Sprintf(" %dms", st.ClockOffsetMs))
	}

	// 컨테이너
	services := s.services()
	add(p.rule(p.f("컨테이너 %d", len(services)), w))
	const cSvc, cState, cHealth, cRst = 22, 12, 12, 9
	add(p.c(dim, "   "+Pad(p.t("서비스"), cSvc)+Pad(p.t("상태"), cState)+Pad(p.t("헬스"), cHealth)+Pad(p.t("재시작"), cRst)+p.t("설비")))

	keyLines := keyBar(homeKeys(root, p), map[bool]string{true: "", false: "(조회 전용)"}[root], w, p)
	if v.message != "" {
		keyLines[len(keyLines)-1] = Fit(" "+v.message, w)
	}
	// 남는 줄을 컨테이너와 이벤트가 나눈다. 이벤트는 구분선 1줄 + 최소 2줄
	free := max(1, h-len(lines)-len(keyLines)-1)
	svcRows := max(1, min(max(1, len(services)), free-2))
	evRows := max(0, free-svcRows)
	start := 0
	if v.svcSel >= svcRows {
		start = v.svcSel - svcRows + 1
	}
	shown := 0
	for i := start; i < len(services) && shown < svcRows; i++ {
		c := services[i]
		sel := i == v.svcSel && v.svcSel >= 0
		q, cur := p, "   "
		if sel {
			q, cur = p.plain(), " > "
		}
		row := cur + Pad(c.Service, cSvc) + Pad(q.status(c.State), cState) + Pad(q.status(orDash(c.Health)), cHealth) +
			Pad(fmt.Sprint(c.Restarts+restartsBy(s, c.Service)), cRst) + equipOf(s, c.Service, q)
		if sel {
			row = p.c(invert, Fit(row, w))
		}
		add(row)
		shown++
	}
	if len(services) == 0 {
		add("   " + p.t("(컨테이너 없음)"))
		shown++
	}
	for ; shown < svcRows; shown++ {
		add("")
	}

	// 이벤트
	add(p.rule(p.t("이벤트"), w))
	ev := s.Events
	if len(ev) > evRows {
		ev = ev[len(ev)-evRows:]
	}
	n := 0
	for _, e := range ev {
		add(p.c(dim, e.Ts.Format("15:04:05")) + " " + p.c(e.color(), e.text(p)))
		n++
	}
	if len(s.Events) == 0 && evRows > 0 {
		if st.LastLocalOp != "" {
			add(" " + p.t("마지막 로컬 조작") + "  " + st.LastLocalOp)
		} else {
			add(" " + p.c(dim, p.t("(이벤트 없음)")))
		}
	}
	return finish(lines, keyLines, w, h)
}

func restartsBy(s *Snapshot, svc string) int {
	if s.State == nil {
		return 0
	}
	return s.State.AgentRestarts[svc]
}

func orDash(s string) string {
	if s == "" {
		return "-"
	}
	return s
}

func firstWord(s string) string { return strings.SplitN(s, " ", 2)[0] }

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
	add(p.titleBar(" "+p.f("컨테이너 %s", svc), s.Now, w))
	add(p.rule("", w))
	c := s.container(svc)
	if c == nil {
		add("  " + p.t("컨테이너 없음"))
	} else {
		add("  " + p.t("상태") + " " + p.status(c.State) + " / " + p.status(orDash(c.Health)) + "   " + p.f("재시작 %d", c.Restarts+restartsBy(s, svc)))
		add("  " + p.t("이미지") + " " + orDash(c.Image))
		if !c.StartedAt.IsZero() {
			add("  " + p.t("시작") + " " + c.StartedAt.Local().Format("2006-01-02 15:04:05"))
		}
	}
	if hs := s.Hist.health[svc]; len(hs) > 0 {
		var x []string
		for _, e := range hs {
			x = append(x, e.Ts.Format("15:04:05")+" "+e.Text)
		}
		add("  " + p.t("헬스 이력") + " " + strings.Join(x, " · "))
	}
	if us := s.Hist.usage[svc]; len(us) > 0 {
		var x []string
		for _, e := range us {
			x = append(x, e.Text)
		}
		add("  " + p.t("CPU·메모리 추이") + " " + strings.Join(x, " → "))
	}
	for _, x := range serviceMetrics(s, svc, p) {
		add("  " + x)
	}
	add(p.rule(p.t("최근 로그"), w))
	keys := keyBar(screenKeys("service", root), "", w, p)
	room := max(0, h-len(l)-len(keys))
	if len(logs) > room {
		logs = logs[len(logs)-room:]
	}
	for _, x := range logs {
		add(" " + x)
	}
	return finish(l, keys, w, h)
}

// serviceMetrics 는 서비스별 지표다 (B14 (8) 표). 값은 edge-status.json 에서 온다.
func serviceMetrics(s *Snapshot, svc string, p painter) []string {
	st := s.S
	if st == nil {
		return nil
	}
	stale := st.EdgeStatusStale || st.EdgeStatus == nil
	var out []string
	if strings.HasPrefix(svc, "collector-") {
		name := strings.TrimPrefix(svc, "collector-")
		for _, d := range s.Drivers {
			if d.Name == name {
				out = append(out, p.f("드라이버 팩 %s %s (%s)  검수 %s (%d인)  읽기 전용", d.Name, d.Version, short7(d.Digest), orDash(d.Review), d.Reviewers))
			}
		}
	}
	if stale && (svc == "uplink" || svc == "cmd" || svc == "health" || strings.HasPrefix(svc, "collector-")) {
		out = append(out, p.status(agent.StaleText)+" ("+p.staleAge(s)+")")
		if strings.HasPrefix(svc, "collector-") {
			out = append(out, deviceConfigLines(s, svc, nil, p)...)
		}
		return out
	}
	switch {
	case svc == "uplink" && st.EdgeStatus.Uplink != nil:
		u := st.EdgeStatus.Uplink
		out = append(out, p.t("브로커")+" "+p.status(connWord(u.BrokerConnected))+" ("+brokerOf(s)+")  "+p.t("저널")+" "+p.status(orDash(u.JournalState))+
			"  "+p.t("모드")+" "+orDash(u.UplinkMode))
		out = append(out, p.f("미전송 %d  가장 오래된 %d초  버퍼 %s  잔여 %.1fh  초당 전송 %.1f  버림 %d", u.BacklogRows, u.OldestAgeS,
			humanBytes(u.BufferBytes), u.BufferRemainH, u.SentPerSec, u.DroppedTotal))
		if u.JournalUnacked != nil {
			out = append(out, p.f("미확인 %d  마지막 전송 %s", *u.JournalUnacked, p.ago(s.Now, u.LastSentTs)))
		}
	case strings.HasPrefix(svc, "collector-"):
		seen := map[string]bool{}
		for _, d := range s.devices() {
			if d.Service != svc {
				continue
			}
			seen[d.D.DeviceID] = true
			out = append(out, p.c(bold, d.D.DeviceID)+"  "+dot(p, d.D.Connected)+"  "+p.f("마지막 수집 %s", p.ago(s.Now, d.D.LastCollectTs))+"  "+
				p.f("태그 GOOD %d / 전체 %d", d.D.TagsGood, d.D.Tags)+"  "+p.f("%.1f건/초  오류 %d", d.D.RatePerSec, d.D.ErrCnt))
			if d.D.Reason != nil && *d.D.Reason != "" {
				out = append(out, "  "+p.t("최근 사유")+" "+*d.D.Reason)
			}
			out = append(out, deviceConfigLines(s, svc, &d.D.DeviceID, p)...)
			if hs := s.Hist.conn[d.D.DeviceID]; len(hs) > 1 {
				var x []string
				for _, e := range hs {
					x = append(x, e.Ts.Format("15:04:05")+" "+p.t(e.Text))
				}
				out = append(out, "  "+p.t("연결 이력")+" "+strings.Join(x, " · "))
			}
		}
		// 상태 파일에 아직 없는 설비 (설정에만 있다)
		if s.Config != nil {
			for _, d := range s.Config.DevicesOf(strings.TrimPrefix(svc, "collector-")) {
				if !seen[d.DeviceID] {
					id := d.DeviceID
					out = append(out, p.c(bold, id)+"  "+p.t("(상태 파일에 아직 없음)"))
					out = append(out, deviceConfigLines(s, svc, &id, p)...)
				}
			}
		}
	case svc == "cmd" && st.EdgeStatus.Cmd != nil:
		out = append(out, cmdLines(s, p)...)
	case svc == "health" && st.EdgeStatus.Health != nil:
		hh := st.EdgeStatus.Health
		sv := "-"
		if hh.ShadowVersion != nil {
			sv = fmt.Sprint(*hh.ShadowVersion)
		}
		out = append(out, p.f("마지막 sys 발행 %s  섀도 버전 %s", p.ago(s.Now, hh.LastSysTs), sv))
	case svc == "localbus":
		out = append(out, p.t("접속 클라이언트·큐 적재·폐기 수: 상태 파일에 없음 (localbus 지표는 C05 가 아직 내리지 않는다)"))
	}
	return out
}

// deviceConfigLines 는 엣지 설정에 적힌 설비 정보다 (엔드포인트, 수집 주기, 태그). only 가 nil 이면 그 수집 서비스의 설비 전부.
func deviceConfigLines(s *Snapshot, svc string, only *string, p painter) []string {
	if s.Config == nil {
		return nil
	}
	var out []string
	for _, d := range s.Config.DevicesOf(strings.TrimPrefix(svc, "collector-")) {
		if only != nil && d.DeviceID != *only {
			continue
		}
		ep, sc := "", "-"
		if d.Endpoint != nil {
			ep = *d.Endpoint
		}
		if d.ScanIntervalMs != nil {
			sc = fmt.Sprintf("%dms", *d.ScanIntervalMs)
		}
		pre := "  "
		if only == nil {
			pre = d.DeviceID + "  "
		}
		var tags []string
		for _, t := range d.Tags {
			tags = append(tags, t.Tag)
		}
		out = append(out, pre+p.t("엔드포인트")+" "+orDash(ep)+"   "+p.t("수집 주기")+" "+sc+"   "+p.f("태그 %d개", len(tags)))
		if len(tags) > 0 {
			out = append(out, "  "+p.t("태그")+" "+strings.Join(tags, ", "))
		}
	}
	return out
}

// cmdLines 는 C04 명령 처리 현황이다 (cmd 상세와 명령 화면이 같이 쓴다).
func cmdLines(s *Snapshot, p painter) []string {
	c := s.S.EdgeStatus.Cmd
	out := []string{p.f("받음 %d  검증 %d  거부 %d  (cmd 컨테이너가 뜬 뒤 누계)", c.Received, c.Verified, c.Rejected)}
	if c.Last != nil {
		rc := ""
		if c.Last.ReasonCode != nil {
			rc = " " + *c.Last.ReasonCode
		}
		out = append(out, p.f("최근 명령 %s %s%s (%s)", short8(c.Last.CommandID), c.Last.Stage, rc, p.ago(s.Now, &c.Last.Ts)))
	} else {
		out = append(out, p.t("최근 명령 없음"))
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

func renderCert(s *Snapshot, root bool, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.titleBar(" "+p.t("인증서"), s.Now, w))
	add(p.rule("", w))
	if s.S == nil || s.S.Cert == nil {
		add("  " + p.t("인증서 없음"))
	} else {
		for _, x := range strings.Split(strings.TrimRight(s.S.Cert.Text(), "\n"), "\n") {
			add("  " + x)
		}
		if s.S.CertRenewFailures > 0 {
			add("  " + p.c(red, p.f("갱신 실패 %d회", s.S.CertRenewFailures)))
		}
	}
	add(p.rule(p.t("갱신 이력"), w))
	if s.State != nil {
		for i := len(s.State.RenewHistory) - 1; i >= 0; i-- {
			r := s.State.RenewHistory[i]
			add(fmt.Sprintf("  %s %-7s %-12s %s %s", time.UnixMilli(r.Ts).Format("01-02 15:04:05"), r.Trigger, r.Result, r.Serial, r.Message))
		}
		if len(s.State.RenewHistory) == 0 {
			add("  " + p.c(dim, p.t("(기록 없음)")))
		}
	}
	add("")
	add("  " + p.c(dim, p.t("자동 갱신: 잔여 30일 이하가 되면 데몬이 갱신한다. 수동 갱신은 엣지당 1시간 3회까지.")))
	return finish(l, keyBar(screenKeys("cert", root), "", w, p), w, h)
}

func renderSync(s *Snapshot, root bool, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.titleBar(" "+p.t("동기화"), s.Now, w))
	add(p.rule(p.t("현재 조합"), w))
	if st := s.State; st != nil {
		add("  " + Pad(p.t("릴리스"), 12) + orDash(st.DeployRev))
		add("  " + Pad(p.t("설정"), 12) + orDash(st.ConfigRev))
		for _, n := range st.Drivers.Names() {
			add("  " + Pad(p.t("드라이버"), 12) + n + " " + st.Drivers.Get(n))
		}
		for _, n := range st.CmdLinks.Names() {
			add("  " + Pad(p.t("명령 링크"), 12) + n + " " + st.CmdLinks.Get(n))
		}
		if st.Previous != nil && !st.Previous.Empty() {
			add("  " + Pad(p.t("직전 릴리스"), 12) + short12(st.Previous.DeployRev) + "  " + p.t("설정") + " " + short12(st.Previous.ConfigRev) + "  " + p.c(dim, p.t("(롤백 대상)")))
		} else {
			add("  " + Pad(p.t("직전 릴리스"), 12) + p.c(dim, p.t("없음 (롤백할 수 없다)")))
		}
		if st.Pending != nil {
			add("  " + Pad(p.t("대기"), 12) + st.Pending.Key())
		}
		for _, f := range st.Failed {
			add("  " + p.status("실패") + " " + short7(strings.Split(f, "|")[0]) + " " + p.t("(릴리스|설정 조합)"))
		}
		for _, f := range st.FailedDrivers {
			add("  " + p.status("실패") + " " + p.t("드라이버") + " " + f)
		}
		for _, f := range st.FailedCmdLinks {
			add("  " + p.status("실패") + " " + p.t("명령 링크") + " " + f)
		}
		for d, why := range st.Rejected {
			add("  " + p.t("거부") + " " + p.t("릴리스") + " " + short7(d) + " " + why)
		}
		for d, why := range st.RejectedDrivers {
			add("  " + p.t("거부") + " " + p.t("드라이버") + " " + short7(d) + " " + why)
		}
		for d, why := range st.RejectedCmdLinks {
			add("  " + p.t("거부") + " " + p.t("명령 링크") + " " + short7(d) + " " + why)
		}
		if s.S != nil && s.S.NextAutoSyncTs > 0 {
			add("  " + Pad(p.t("다음 자동"), 12) + p.until(s.Now, time.UnixMilli(s.S.NextAutoSyncTs)) + " " + p.f("(주기 %s)", shortDur(s.S.SyncIntervalS)))
		}
		add(p.rule(p.t("최근 10회"), w))
		for i := len(st.SyncHistory) - 1; i >= 0; i-- {
			r := st.SyncHistory[i]
			add(fmt.Sprintf("  %s %-6s ", time.UnixMilli(r.EndTs).Format("01-02 15:04:05"), r.Trigger) + p.syncText(r.Result) + "  " + firstLineOf(r.Summary))
		}
		if len(st.SyncHistory) == 0 {
			add("  " + p.c(dim, p.t("(기록 없음)")))
		}
	}
	return finish(l, keyBar(screenKeys("sync", root), "", w, p), w, h)
}

// renderJournal 은 저널(끊겼을 때 쌓아 두는 버퍼)과 업링크 상세다 ([u]).
func renderJournal(s *Snapshot, root bool, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	kv := func(label, val string) { add("  " + Pad(p.t(label), 16) + val) }
	add(p.titleBar(" "+p.t("저널·업링크"), s.Now, w))
	add(p.rule("", w))
	st := s.S
	switch {
	case st == nil || st.EdgeStatusStale || st.EdgeStatus == nil:
		add("  " + p.status(agent.StaleText) + " (" + p.staleAge(s) + ")")
		add("  " + p.t("상태 파일(5초 주기)이 멈췄다. health 컨테이너를 확인한다."))
	case st.EdgeStatus.Uplink == nil:
		add("  " + p.t("uplink 정보 없음"))
	default:
		u := st.EdgeStatus.Uplink
		kv("저널 상태", p.status(orDash(u.JournalState)))
		if u.UplinkMode != "" {
			kv("전송 모드", p.status(u.UplinkMode))
		}
		kv("사이트 브로커", dot(p, u.BrokerConnected)+"  "+brokerOf(s))
		hs := "offline"
		if u.HostStateOnline {
			hs = "online"
		}
		kv("호스트 STATE", p.status(hs))
		kv("미전송", p.f("%d행", u.BacklogRows)+"  "+p.f("가장 오래된 것 %d초", u.OldestAgeS))
		if u.JournalUnacked != nil {
			kv("미확인", fmt.Sprint(*u.JournalUnacked))
		}
		kv("버퍼 크기", humanBytes(u.BufferBytes))
		remain := fmt.Sprintf("%.1fh", u.BufferRemainH)
		if u.BufferRemainH >= 9999 {
			remain = p.t("9999h 이상")
		} else if u.BufferRemainH < 24 {
			remain = p.c(red, remain)
		}
		kv("버퍼 잔여", remain)
		kv("초당 전송", fmt.Sprintf("%.1f", u.SentPerSec))
		kv("마지막 전송", p.ago(s.Now, u.LastSentTs))
		drop := fmt.Sprint(u.DroppedTotal)
		if u.DroppedTotal > 0 {
			drop = p.c(red, drop)
		}
		kv("버림 (누계)", drop)
		if u.JournalCompleteUntilTs != nil && *u.JournalCompleteUntilTs > 0 {
			kv("전송 완료 시점", time.UnixMilli(*u.JournalCompleteUntilTs).Format("2006-01-02 15:04:05"))
		}
	}
	if m := s.Host; m != nil {
		kv("저널 파티션", p.pct(m.Disk.BufferPct, 80, 90)+"  "+s.JournalDir)
	}
	add(p.rule(p.t("상태 읽는 법"), w))
	add("  " + Pad("LIVE", 11) + p.t("받는 대로 사이트 브로커로 보낸다 (정상)"))
	add("  " + Pad("HOLD", 11) + p.t("브로커 끊김 또는 호스트 STATE offline. 저널에 쌓는다"))
	add("  " + Pad("REPLAY", 11) + p.t("다시 이어져 쌓인 것을 보내는 중 (정상 복귀 과정)"))
	add("  " + Pad("CONGESTED", 11) + p.t("전송이 밀려 속도를 조절하는 중"))
	return finish(l, keyBar(screenKeys("journal", root), "", w, p), w, h)
}

// renderCmd 는 명령(제어) 경로 화면이다 ([c]): 로컬 명령 스위치, C04 처리 현황, 명령 링크.
func renderCmd(s *Snapshot, root bool, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.titleBar(" "+p.t("명령"), s.Now, w))
	add(p.rule(p.t("로컬 명령 스위치"), w))
	sw := "disabled"
	if s.S != nil {
		sw = s.S.CmdSwitch
	}
	word := p.status(switchWord(sw))
	if sw != "enabled" {
		add("  " + word + "  " + p.t("— 내려온 명령을 모두 거부한다 (E_LOCAL_DISABLED). 설비 쓰기가 일어나지 않는다"))
	} else {
		add("  " + word + "  " + p.t("— 서명 검증을 통과한 명령을 설비에 쓴다"))
	}
	add("  " + p.c(dim, p.t("바꾸기는 엣지 PC 콘솔에서만 된다 (원격 세션 거부). CLI: iiot-agent local cmd-switch on|off")))
	add(p.rule(p.t("명령 처리 (cmd 컨테이너)"), w))
	if c := s.container("cmd"); c != nil {
		add("  " + p.t("컨테이너") + " " + p.status(c.State) + " / " + p.status(orDash(c.Health)))
	} else {
		add("  " + p.t("컨테이너 없음"))
	}
	st := s.S
	switch {
	case st == nil || st.EdgeStatusStale || st.EdgeStatus == nil:
		add("  " + p.status(agent.StaleText) + " (" + p.staleAge(s) + ")")
	case st.EdgeStatus.Cmd == nil:
		add("  " + p.t("명령 처리 정보 없음"))
	default:
		for _, x := range cmdLines(s, p) {
			add("  " + x)
		}
	}
	add(p.rule(p.f("명령 링크 %d", len(s.CmdLinks)), w))
	if len(s.CmdLinks) == 0 {
		add("  " + p.c(dim, p.t("(적용된 명령 링크 없음)")))
	} else {
		add(p.c(dim, "  "+Pad(p.t("이름"), 14)+Pad(p.t("버전"), 10)+Pad(p.t("다이제스트"), 22)+p.t("설비")))
		for _, c := range s.CmdLinks {
			devs := "-"
			if len(c.Devices) > 0 {
				devs = strings.Join(c.Devices, ", ")
			}
			name := c.Name
			if c.Dev {
				name += " (dev)"
			}
			add("  " + Pad(name, 14) + Pad(orDash(c.Version), 10) + Pad(short12(c.Digest), 22) + devs)
		}
	}
	return finish(l, keyBar(screenKeys("cmd", root), "", w, p), w, h)
}

func renderLogs(title string, logs []string, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.titleBar(" "+p.f("로그 %s", title)+"  "+p.t("(2초마다 다시 읽는다)"), time.Now(), w))
	add(p.rule("", w))
	keys := keyBar(screenKeys("logs", false), "", w, p)
	room := max(0, h-len(l)-len(keys))
	if len(logs) > room {
		logs = logs[len(logs)-room:]
	}
	for _, x := range logs {
		add(" " + x)
	}
	return finish(l, keys, w, h)
}

func renderHelp(root bool, w, h int, p painter) []string {
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	row := func(k, text string) { add("  " + Pad(k, 9) + p.t(text)) }
	add(p.titleBar(" "+p.t("도움말"), time.Now(), w))
	add(p.rule("", w))
	row("↑ ↓", "컨테이너 선택")
	row("Enter", "선택한 컨테이너의 상세 (지표, 설비, 최근 로그)")
	row("s", "동기화 화면 (현재 조합, 최근 10회, 실패·거부)")
	row("n", "인증서 화면 (내용, 갱신 이력)")
	row("l", "선택한 컨테이너의 로그")
	row("u", "저널·업링크 상세")
	row("c", "명령 화면 (로컬 명령 스위치, 처리 현황, 명령 링크)")
	row("a", "에이전트(데몬) 로그")
	row("d", "진단 파일 만들기 (꾸러미·토큰·키는 넣지 않는다)")
	row("L", "한국어 / English 전환")
	row("Esc", "뒤로")
	row("q", "끝내기")
	add("")
	if root {
		row("b", "직전 릴리스로 롤백 (y/N 확인)")
		row("r", "선택한 컨테이너 재시작 (이름 입력. cmd 는 경고를 한 번 더)")
		add("  " + p.t("동기화 화면의 s 는 지금 동기화, 인증서 화면의 r 은 지금 갱신, 명령 화면의 t 는 스위치 전환이다."))
	} else {
		add("  " + p.t("변경 조작(동기화, 롤백, 갱신, 재시작, 스위치)은 root 권한(sudo)으로 실행했을 때만 보인다."))
	}
	add("")
	add("  " + p.t("상태 파일이 15초 넘게 갱신되지 않으면 저널·설비 값 대신 '상태 정보 지연' 을 표시한다."))
	add("  " + p.t("변경 조작은 /var/log/iiot-agent-audit.log 에 남는다."))
	return finish(l, keyBar(screenKeys("help", root), "", w, p), w, h)
}

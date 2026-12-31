package tui

import (
	"context"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"golang.org/x/term"

	"github.com/myiot/iiot-agent/internal/agent"
)

// Options 는 ui 실행 선택이다.
type Options struct {
	Once      bool     // 글자로 한 번 출력하고 끝낸다 (터미널이 아니어도 같다, S2-33)
	AuditArgs []string // 감사 기록에 남길 인자
	Out       io.Writer
	In        *os.File
	Root      *bool  // nil 이면 os.Geteuid()==0
	Width     int    // --once 출력 폭 (0 이면 80)
	Height    int    // --once 출력 높이 (0 이면 24)
	Lang      string // "ko"(기본) 또는 "en". 비면 IIOT_UI_LANG 을 본다
}

// langOf 는 화면 언어를 정한다: --lang, 없으면 IIOT_UI_LANG, 없으면 한국어.
func langOf(o Options) string {
	l := o.Lang
	if l == "" {
		l = os.Getenv("IIOT_UI_LANG")
	}
	if strings.HasPrefix(strings.ToLower(l), "en") {
		return "en"
	}
	return "ko"
}

// RefreshEvery 는 다시 그리는 주기다 (B14 (8) MUST 2초).
const RefreshEvery = 2 * time.Second

// Run 은 관리 화면을 띄운다. 종료 코드를 돌려준다.
func Run(ctx context.Context, a *agent.Agent, o Options) int {
	if o.Out == nil {
		o.Out = os.Stdout
	}
	if o.In == nil {
		o.In = os.Stdin
	}
	root := os.Geteuid() == 0
	if o.Root != nil {
		root = *o.Root
	}
	outFile, _ := o.Out.(*os.File)
	tty := outFile != nil && term.IsTerminal(int(outFile.Fd())) && term.IsTerminal(int(o.In.Fd()))
	if o.Once || !tty {
		return Once(ctx, a, o.Out, root, o.Width, o.Height, langOf(o))
	}
	u := &ui{a: a, o: o, root: root, out: outFile, hist: newHistory(), stats: map[string]Stat{}, v: &view{screen: "home"},
		redraw: make(chan struct{}, 1), lang: langOf(o), watch: &watcher{}}
	u.events = newEventLog(a.Now, u.poke)
	return u.loop(ctx)
}

// Once 는 홈 화면을 색 없이 한 번 출력한다 (터미널이 아니거나 --once).
func Once(ctx context.Context, a *agent.Agent, w io.Writer, root bool, width, height int, lang string) int {
	if width <= 0 {
		width = 80
	}
	auto := height <= 0
	if auto {
		height = 24
	}
	sctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	stats := readStats(sctx, a)
	cancel()
	s := collect(ctx, a, stats, newHistory())
	if auto {
		// 화면이 아니라 글자 출력이므로 컨테이너가 많으면 줄을 늘려 모두 보인다 (고정 20줄 + 컨테이너)
		height = max(height, 20+len(s.Containers))
	}
	for _, l := range renderHome(s, &view{screen: "home", svcSel: -1}, root, width, height, painter{lang: lang}) {
		fmt.Fprintln(w, strings.TrimRight(l, " "))
	}
	return 0
}

type prompt struct {
	label    string
	input    string
	yesNo    bool
	onSubmit func(string)
}

type op struct {
	title  event
	steps  map[string]string // 단계 → 상태 글자
	detail map[string]string
	lines  []string
	done   bool
	failed bool
	result string
}

type ui struct {
	a      *agent.Agent
	o      Options
	root   bool
	out    *os.File
	hist   *history
	mu     sync.Mutex
	stats  map[string]Stat
	v      *view
	snap   *Snapshot
	logs   []string
	prompt *prompt
	op     *op
	redraw chan struct{}
	quit   bool
	lang   string
	events *eventLog
	watch  *watcher
}

func (u *ui) p() painter { return painter{on: true, lang: u.lang} }

// note 는 결과를 맨 아래 줄에 보이고 이벤트에도 남긴다.
func (u *ui) note(level int, format string, args ...interface{}) {
	e := event{Ts: u.now(), Level: level, Format: format, Args: args}
	u.v.message = e.text(u.p())
	if u.events != nil {
		u.events.push(e)
	}
}

func (u *ui) now() time.Time {
	if u.a != nil {
		return u.a.Now()
	}
	return time.Now()
}

func (u *ui) poke() {
	select {
	case u.redraw <- struct{}{}:
	default:
	}
}

func (u *ui) loop(ctx context.Context) int {
	fd := int(u.o.In.Fd())
	old, err := term.MakeRaw(fd)
	if err != nil {
		return Once(ctx, u.a, u.o.Out, u.root, 0, 0, u.lang)
	}
	defer term.Restore(fd, old)
	// 다른 화면(alt screen), 커서 숨김. 끝나면 되돌린다
	fmt.Fprint(u.out, "\x1b[?1049h\x1b[?25l")
	defer fmt.Fprint(u.out, "\x1b[?25h\x1b[?1049l")
	// 에이전트 로그가 화면을 깨지 않게 이벤트 칸으로 돌린다 (ui 안에서 돈 동기화·갱신·롤백의 진행이 보인다)
	u.a.Log.SetFlags(0)
	u.a.Log.SetOutput(u.events)
	u.events.add(lvInfo, "관리 화면 시작 (사용자 %s). 변경 조작은 감사 기록에 남는다", agent.OSUser())

	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	keys := make(chan string, 16)
	go readKeys(u.o.In, keys)
	go u.statsLoop(ctx)

	tick := time.NewTicker(RefreshEvery)
	defer tick.Stop()
	u.refresh(ctx)
	for !u.quit {
		u.draw()
		select {
		case <-ctx.Done():
			return 0
		case k := <-keys:
			u.key(ctx, k)
		case <-tick.C:
			u.refresh(ctx)
		case <-u.redraw:
		}
	}
	return 0
}

func (u *ui) statsLoop(ctx context.Context) {
	for {
		st := readStats(ctx, u.a)
		u.mu.Lock()
		u.stats = st
		u.mu.Unlock()
		select {
		case <-ctx.Done():
			return
		case <-time.After(4 * time.Second):
		}
	}
}

func (u *ui) refresh(ctx context.Context) {
	u.mu.Lock()
	stats := u.stats
	u.mu.Unlock()
	s := collect(ctx, u.a, stats, u.hist)
	u.watch.observe(s, u.events)
	u.mu.Lock()
	u.snap = s
	u.mu.Unlock()
	switch u.v.screen {
	case "service":
		u.logs = u.a.LogLines(ctx, u.v.target, 50)
	case "logs":
		u.logs = u.a.LogLines(ctx, u.v.target, 200)
	}
}

func (u *ui) size() (int, int) {
	w, h, err := term.GetSize(int(u.out.Fd()))
	if err != nil || w < 40 || h < 10 {
		return 80, 24
	}
	return w, h
}

func (u *ui) draw() {
	w, h := u.size()
	p := u.p()
	u.mu.Lock()
	s := u.snap
	u.mu.Unlock()
	if s == nil {
		return
	}
	s.Events = u.events.snapshot()
	var lines []string
	switch {
	case u.op != nil:
		lines = u.renderOp(w, h, p)
	default:
		switch u.v.screen {
		case "service":
			lines = renderService(s, u.v.target, u.logs, u.root, w, h, p)
		case "cert":
			lines = renderCert(s, u.root, w, h, p)
		case "sync":
			lines = renderSync(s, u.root, w, h, p)
		case "journal":
			lines = renderJournal(s, u.root, w, h, p)
		case "cmd":
			lines = renderCmd(s, u.root, w, h, p)
		case "logs":
			title := u.v.target
			if title == "" {
				title = "iiot-agent"
			}
			lines = renderLogs(title, u.logs, w, h, p)
		case "help":
			lines = renderHelp(u.root, w, h, p)
		default:
			lines = renderHome(s, u.v, u.root, w, h, p)
		}
	}
	if u.prompt != nil && len(lines) > 0 {
		lines[len(lines)-1] = Fit(p.c(invert, " "+u.prompt.label+u.prompt.input+"▏"), w)
	}
	var b strings.Builder
	b.WriteString("\x1b[H")
	for i, l := range lines {
		b.WriteString(Trunc(l, w))
		b.WriteString("\x1b[K")
		if i < len(lines)-1 {
			b.WriteString("\r\n")
		}
	}
	b.WriteString("\x1b[J")
	u.out.WriteString(b.String())
}

func (u *ui) renderOp(w, h int, p painter) []string {
	u.mu.Lock()
	defer u.mu.Unlock()
	o := u.op
	var l []string
	add := func(x string) { l = append(l, Fit(x, w)) }
	add(p.titleBar(" "+o.title.text(p), u.now(), w))
	add(p.rule("", w))
	if o.steps != nil {
		for i, st := range agent.SyncSteps {
			mark := o.steps[st]
			if mark == "" {
				mark = "대기"
			}
			add(fmt.Sprintf("  [%d/%d] %s %s  %s", i+1, len(agent.SyncSteps), Pad(st, 12), Pad(p.status(mark), 8), o.detail[st]))
		}
		add("")
	}
	for _, x := range o.lines {
		add("  " + x)
	}
	if o.done {
		add("")
		if o.failed {
			add("  " + p.c(red, o.result))
		} else {
			add("  " + p.c(green, o.result))
		}
	}
	var keys []string
	if o.done {
		keys = keyBar([]keyItem{{"Esc", "뒤로"}}, "", w, p)
	} else {
		keys = []string{Fit(p.c(dim, " "+p.t("진행 중… (잠금을 기다리면 최대 30초)")), w)}
	}
	return finish(l, keys, w, h)
}

// readKeys 는 raw 모드 입력을 키 이름으로 바꾼다.
func readKeys(in *os.File, out chan<- string) {
	buf := make([]byte, 64)
	for {
		n, err := in.Read(buf)
		if err != nil {
			close(out)
			return
		}
		b := buf[:n]
		for len(b) > 0 {
			switch {
			case len(b) >= 3 && b[0] == 0x1b && b[1] == '[':
				out <- map[byte]string{'A': "up", 'B': "down", 'C': "right", 'D': "left"}[b[2]]
				b = b[3:]
			case b[0] == 0x1b:
				out <- "esc"
				b = b[1:]
			case b[0] == '\r' || b[0] == '\n':
				out <- "enter"
				b = b[1:]
			case b[0] == '\t':
				out <- "tab"
				b = b[1:]
			case b[0] == 0x7f || b[0] == 0x08:
				out <- "bs"
				b = b[1:]
			case b[0] == 0x03:
				out <- "ctrl-c"
				b = b[1:]
			default:
				r := []rune(string(b))
				if len(r) == 0 {
					b = nil
					continue
				}
				out <- string(r[0])
				b = b[len(string(r[0])):]
			}
		}
	}
}

func (u *ui) key(ctx context.Context, k string) {
	if k == "ctrl-c" {
		u.quit = true
		return
	}
	if p := u.prompt; p != nil {
		switch {
		case k == "esc":
			u.prompt = nil
			u.v.message = u.p().t("취소했다")
		case p.yesNo:
			u.prompt = nil
			if k == "y" || k == "Y" {
				p.onSubmit("y")
			} else {
				u.v.message = u.p().t("취소했다")
			}
		case k == "enter":
			u.prompt = nil
			p.onSubmit(p.input)
		case k == "bs":
			if r := []rune(p.input); len(r) > 0 {
				p.input = string(r[:len(r)-1])
			}
		case len([]rune(k)) == 1:
			p.input += k
		}
		return
	}
	if u.op != nil {
		u.mu.Lock()
		done := u.op.done
		u.mu.Unlock()
		if done && (k == "esc" || k == "enter" || k == "q") {
			u.op = nil
			u.refresh(ctx)
		}
		return
	}
	u.v.message = ""
	s := u.snap
	p := u.p()
	needRoot := func() bool {
		if !u.root {
			u.v.message = p.t("변경 조작은 root 권한이 필요하다 (sudo iiot-agent ui)")
		}
		return u.root
	}
	if k == "L" {
		if u.lang == "en" {
			u.lang = "ko"
		} else {
			u.lang = "en"
		}
		return
	}
	if u.v.screen != "home" {
		switch k {
		case "esc":
			if u.v.screen == "logs" && u.v.back != "" {
				u.v.screen, u.v.back = u.v.back, ""
				u.refresh(ctx)
			} else {
				u.v.screen = "home"
			}
		case "q":
			u.quit = true
		case "l":
			if u.v.screen == "service" {
				u.v.screen, u.v.back = "logs", "service"
				u.refresh(ctx)
			}
		case "r":
			switch u.v.screen {
			case "service":
				if needRoot() {
					u.askRestart(ctx, u.v.target)
				}
			case "cert":
				if needRoot() {
					u.prompt = &prompt{label: p.t("인증서를 지금 갱신할까? uplink 가 재시작된다 (y/N) "), yesNo: true, onSubmit: func(string) { u.runRenew(ctx) }}
				}
			}
		case "s":
			if u.v.screen == "sync" && needRoot() {
				u.prompt = &prompt{label: p.t("지금 동기화할까? (y/N) "), yesNo: true, onSubmit: func(string) { u.runSync(ctx) }}
			}
		case "b":
			if u.v.screen == "sync" && needRoot() {
				u.askRollback(ctx)
			}
		case "t":
			if u.v.screen == "cmd" && needRoot() {
				u.askSwitch(ctx)
			}
		}
		return
	}
	nSvc := 0
	if s != nil {
		nSvc = len(s.services())
	}
	selected := func() (string, bool) {
		if nSvc == 0 {
			u.v.message = p.t("컨테이너가 없다")
			return "", false
		}
		return s.services()[clamp(u.v.svcSel, nSvc)].Service, true
	}
	switch k {
	case "q":
		u.quit = true
	case "up":
		u.v.svcSel = clamp(u.v.svcSel-1, nSvc)
	case "down":
		u.v.svcSel = clamp(u.v.svcSel+1, nSvc)
	case "enter":
		if svc, ok := selected(); ok {
			u.v.screen, u.v.target = "service", svc
			u.refresh(ctx)
		}
	case "s":
		u.v.screen = "sync"
	case "n":
		u.v.screen = "cert"
	case "u":
		u.v.screen = "journal"
	case "c":
		u.v.screen = "cmd"
	case "?":
		u.v.screen = "help"
	case "l":
		if svc, ok := selected(); ok {
			u.v.screen, u.v.target, u.v.back = "logs", svc, ""
			u.refresh(ctx)
		}
	case "a":
		u.v.screen, u.v.target, u.v.back = "logs", "", ""
		u.refresh(ctx)
	case "d":
		out := filepath.Join(os.TempDir(), "iiot-diag-"+time.Now().Format("20060102-150405")+".tar.gz")
		if err := u.a.Diag(ctx, out); err != nil {
			u.note(lvErr, "진단 파일 실패: %s", err.Error())
		} else {
			u.note(lvOK, "진단 파일: %s", out)
		}
	case "b":
		if needRoot() {
			u.askRollback(ctx)
		}
	case "r":
		if needRoot() {
			if svc, ok := selected(); ok {
				u.askRestart(ctx, svc)
			}
		}
	}
}

func clamp(i, n int) int {
	if n == 0 || i < 0 {
		return 0
	}
	if i >= n {
		return n - 1
	}
	return i
}

func (u *ui) askRestart(ctx context.Context, svc string) {
	p := u.p()
	label := p.f("재시작할 컨테이너 이름을 입력한다 (%s): ", svc)
	if svc == "cmd" {
		label = p.t("경고: cmd 를 재시작하면 진행 중인 명령이 끊긴다. 계속하려면 이름 입력 (cmd): ")
	}
	u.prompt = &prompt{label: label, onSubmit: func(in string) {
		if strings.TrimSpace(in) != svc {
			u.v.message = u.p().t("이름이 달라 재시작하지 않았다")
			return
		}
		u.runOp(ctx, event{Format: "컨테이너 재시작 %s", Args: []interface{}{svc}}, false, func() (event, error) {
			err := u.a.RestartService(ctx, svc)
			u.a.Audit("ui restart "+svc, u.o.AuditArgs, agent.AuditResult(err))
			return event{Format: "%s 재시작 완료", Args: []interface{}{svc}}, err
		})
	}}
}

// askRollback 은 직전 릴리스로 되돌릴지 묻는다. 되돌릴 것이 없으면 묻지 않는다.
func (u *ui) askRollback(ctx context.Context) {
	p := u.p()
	u.mu.Lock()
	s := u.snap
	u.mu.Unlock()
	if s == nil || s.State == nil || s.State.Previous == nil || s.State.Previous.Empty() {
		u.v.message = p.t("되돌릴 직전 릴리스가 없다")
		return
	}
	prev := short12(s.State.Previous.DeployRev)
	u.prompt = &prompt{label: p.f("직전 릴리스 %s 로 롤백할까? 컨테이너가 모두 다시 뜬다 (y/N) ", prev), yesNo: true, onSubmit: func(string) {
		u.runOp(ctx, event{Format: "롤백: 직전 릴리스 %s", Args: []interface{}{prev}}, false, func() (event, error) {
			err := u.a.Rollback(ctx)
			u.a.Audit("ui rollback", u.o.AuditArgs, agent.AuditResult(err))
			return event{Format: "롤백 완료: 릴리스 %s", Args: []interface{}{prev}}, err
		})
	}}
}

// askSwitch 는 로컬 명령 스위치를 반대로 바꿀지 묻는다. 원격 세션이면 에이전트가 거부한다 (종료 32).
func (u *ui) askSwitch(ctx context.Context) {
	p := u.p()
	on := u.a.CmdSwitch() != "enabled"
	label := p.t("로컬 명령 스위치를 끌까? 내려온 명령을 모두 거부한다 (y/N) ")
	if on {
		label = p.t("로컬 명령 스위치를 켤까? 검증된 명령이 설비에 쓰인다 (y/N) ")
	}
	u.prompt = &prompt{label: label, yesNo: true, onSubmit: func(string) {
		err := u.a.SetCmdSwitch(on, os.Getenv)
		u.a.Audit("ui cmd-switch "+map[bool]string{true: "on", false: "off"}[on], u.o.AuditArgs, agent.AuditResult(err))
		if err != nil {
			u.note(lvErr, "명령 스위치 변경 실패: %s", err.Error())
		} else {
			u.note(lvWarn, "로컬 명령 스위치: %s", tr(switchWord(u.a.CmdSwitch())))
		}
		u.refresh(ctx)
	}}
}

func (u *ui) runSync(ctx context.Context) {
	u.runOp(ctx, event{Format: "지금 동기화"}, true, func() (event, error) {
		res, err := u.a.SyncWith(ctx, agent.SyncOpts{Trigger: "manual"})
		u.a.Audit("ui sync", u.o.AuditArgs, agent.AuditResult(err))
		if res != nil {
			u.mu.Lock()
			u.op.lines = append(u.op.lines, strings.Split(strings.TrimRight(u.p().t("변경 요약:")+"\n"+res.Change.Text(), "\n"), "\n")...)
			u.mu.Unlock()
		}
		return event{Format: "동기화 완료"}, err
	})
}

func (u *ui) runRenew(ctx context.Context) {
	u.runOp(ctx, event{Format: "인증서 갱신"}, false, func() (event, error) {
		_, err := u.a.RenewWith(ctx, agent.RenewOpts{Trigger: "manual"})
		u.a.Audit("ui renew", u.o.AuditArgs, agent.AuditResult(err))
		if err != nil {
			return event{}, err
		}
		ci, _ := u.a.CertShow()
		if ci != nil {
			return event{Format: "갱신 완료: 일련번호 %s, 만료 %s (잔여 %d일). uplink 재시작", Args: []interface{}{ci.Serial, ci.NotAfter, ci.DaysLeft}}, nil
		}
		return event{Format: "갱신 완료"}, nil
	})
}

// runOp 는 변경 조작을 백그라운드로 돌리며 진행을 보여 준다. 시작과 결과는 이벤트에도 남는다.
func (u *ui) runOp(ctx context.Context, title event, steps bool, fn func() (event, error)) {
	o := &op{title: title}
	if steps {
		o.steps, o.detail = map[string]string{}, map[string]string{}
	}
	u.op = o
	title.Ts, title.Level = u.now(), lvHead
	u.events.push(title)
	u.a.Progress = func(step, status, detail string) {
		u.mu.Lock()
		if o.steps != nil {
			o.steps[step] = map[string]string{"start": "진행", "ok": "완료", "fail": "실패", "skip": "건너뜀"}[status]
			o.detail[step] = detail
		}
		u.mu.Unlock()
		u.poke()
	}
	go func() {
		msg, err := fn()
		u.mu.Lock()
		o.done = true
		if err != nil {
			o.failed = true
			msg = event{Format: "실패 (종료 코드 %d): %v", Args: []interface{}{agent.CodeOf(err), err}}
			msg.Level = lvErr
		} else {
			msg.Level = lvOK
		}
		o.result = msg.text(u.p())
		u.mu.Unlock()
		msg.Ts = u.now()
		u.events.push(msg)
		u.a.Progress = nil
		u.poke()
	}()
}

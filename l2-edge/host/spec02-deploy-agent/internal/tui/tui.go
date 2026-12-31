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
	Root      *bool // nil 이면 os.Geteuid()==0
	Width     int   // --once 출력 폭 (0 이면 80)
	Height    int   // --once 출력 높이 (0 이면 24)
}

// RefreshEvery 는 다시 그리는 주기다 (B14 (8) MUST 2초).
const RefreshEvery = 2 * time.Second

// Run 은 대시보드를 띄운다. 종료 코드를 돌려준다.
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
		return Once(ctx, a, o.Out, root, o.Width, o.Height)
	}
	u := &ui{a: a, o: o, root: root, out: outFile, hist: newHistory(), stats: map[string]Stat{}, v: &view{screen: "home", area: areaServices},
		redraw: make(chan struct{}, 1)}
	return u.loop(ctx)
}

// Once 는 홈 화면을 색 없이 한 번 출력한다 (터미널이 아니거나 --once).
func Once(ctx context.Context, a *agent.Agent, w io.Writer, root bool, width, height int) int {
	if width <= 0 {
		width = 80
	}
	if height <= 0 {
		height = 24
	}
	sctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	stats := readStats(sctx, a)
	cancel()
	s := collect(ctx, a, stats, newHistory())
	for _, l := range renderHome(s, &view{screen: "home", area: -1}, root, width, height, painter{}) {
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
	title  string
	steps  map[string]string // 단계 → 상태 글자
	detail map[string]string
	lines  []string
	done   bool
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
		return Once(ctx, u.a, u.o.Out, u.root, 0, 0)
	}
	defer term.Restore(fd, old)
	// 다른 화면(alt screen), 커서 숨김. 끝나면 되돌린다
	fmt.Fprint(u.out, "\x1b[?1049h\x1b[?25l")
	defer fmt.Fprint(u.out, "\x1b[?25h\x1b[?1049l")
	// 에이전트 로그가 화면을 깨지 않게 버린다 (로그는 l 화면에서 본다)
	u.a.Log.SetOutput(io.Discard)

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
	p := painter{on: true}
	u.mu.Lock()
	s := u.snap
	u.mu.Unlock()
	if s == nil {
		return
	}
	var lines []string
	switch {
	case u.op != nil:
		lines = u.renderOp(w, h, p)
	default:
		switch u.v.screen {
		case "service":
			lines = renderService(s, u.v.target, u.logs, u.root, w, h, p)
		case "device":
			lines = renderDevice(s, u.v.target, w, h, p)
		case "cert":
			lines = renderCert(s, w, h, p)
		case "sync":
			lines = renderSync(s, w, h, p)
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
	add(p.c(bold, " "+o.title))
	add(Rule("", w))
	if o.steps != nil {
		for i, st := range agent.SyncSteps {
			mark := o.steps[st]
			if mark == "" {
				mark = "대기"
			}
			add(fmt.Sprintf("  [%d/%d] %s %s  %s", i+1, len(agent.SyncSteps), Pad(st, 12), Pad(p.status(mark), 6), o.detail[st]))
		}
		add("")
	}
	for _, x := range o.lines {
		add("  " + x)
	}
	if o.done {
		add("")
		add("  " + o.result)
	}
	for len(l) < h-1 {
		add("")
	}
	if o.done {
		add(p.c(dim, " Esc 뒤로"))
	} else {
		add(p.c(dim, " 진행 중… (잠금을 기다리면 최대 30초)"))
	}
	return l[:min(len(l), h)]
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
		case p.yesNo:
			u.prompt = nil
			if k == "y" || k == "Y" {
				p.onSubmit("y")
			} else {
				u.v.message = "취소했다"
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
	if u.v.screen != "home" {
		switch k {
		case "esc":
			u.v.screen = "home"
		case "q":
			u.quit = true
		case "l":
			if u.v.screen == "service" {
				u.v.screen = "logs"
				u.refresh(ctx)
			}
		case "x":
			if u.v.screen == "service" && u.root {
				u.askRestart(ctx, u.v.target)
			}
		}
		return
	}
	nDev, nSvc := 0, 0
	if s != nil {
		nDev, nSvc = len(s.devices()), len(s.services())
	}
	switch k {
	case "q":
		u.quit = true
	case "tab":
		u.v.area = (u.v.area + 1) % areaCount
	case "up", "down":
		d := 1
		if k == "up" {
			d = -1
		}
		switch u.v.area {
		case areaDevices:
			u.v.devSel = clamp(u.v.devSel+d, nDev)
		case areaServices:
			u.v.svcSel = clamp(u.v.svcSel+d, nSvc)
		}
	case "enter":
		switch u.v.area {
		case areaDevices:
			if nDev > 0 {
				u.v.screen, u.v.target = "device", s.devices()[u.v.devSel].D.DeviceID
			}
		case areaServices:
			if nSvc > 0 {
				u.v.screen, u.v.target = "service", s.services()[u.v.svcSel].Service
				u.refresh(ctx)
			}
		case areaCert:
			u.v.screen = "cert"
		case areaSync:
			u.v.screen = "sync"
		}
	case "?":
		u.v.screen = "help"
	case "l":
		u.v.screen, u.v.target = "logs", ""
		if u.v.area == areaServices && nSvc > 0 {
			u.v.target = s.services()[u.v.svcSel].Service
		}
		u.refresh(ctx)
	case "d":
		out := filepath.Join(os.TempDir(), "iiot-diag-"+time.Now().Format("20060102-150405")+".tar.gz")
		if err := u.a.Diag(ctx, out); err != nil {
			u.v.message = "진단 파일 실패: " + err.Error()
		} else {
			u.v.message = "진단 파일: " + out
		}
	case "s", "r", "x":
		if !u.root {
			u.v.message = "변경 조작은 root 권한이 필요하다 (sudo iiot-agent ui)"
			return
		}
		switch k {
		case "s":
			u.prompt = &prompt{label: "지금 동기화할까? (y/N) ", yesNo: true, onSubmit: func(string) { u.runSync(ctx) }}
		case "r":
			u.prompt = &prompt{label: "인증서를 지금 갱신할까? uplink 가 재시작된다 (y/N) ", yesNo: true, onSubmit: func(string) { u.runRenew(ctx) }}
		case "x":
			if nSvc > 0 && u.v.area == areaServices {
				u.askRestart(ctx, s.services()[u.v.svcSel].Service)
			} else {
				u.v.message = "서비스 영역(Tab)에서 서비스를 고른 뒤 x"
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
	label := "재시작할 서비스 이름을 입력한다 (" + svc + "): "
	if svc == "cmd" {
		label = "경고: cmd 를 재시작하면 진행 중인 명령이 끊긴다. 계속하려면 서비스 이름 입력 (cmd): "
	}
	u.prompt = &prompt{label: label, onSubmit: func(in string) {
		if strings.TrimSpace(in) != svc {
			u.v.message = "이름이 달라 재시작하지 않았다"
			return
		}
		u.runOp(ctx, "서비스 재시작 "+svc, false, func() (string, error) {
			err := u.a.RestartService(ctx, svc)
			u.a.Audit("ui restart "+svc, u.o.AuditArgs, agent.AuditResult(err))
			return svc + " 재시작", err
		})
	}}
}

func (u *ui) runSync(ctx context.Context) {
	u.runOp(ctx, "지금 동기화", true, func() (string, error) {
		res, err := u.a.SyncWith(ctx, agent.SyncOpts{Trigger: "manual"})
		u.a.Audit("ui sync", u.o.AuditArgs, agent.AuditResult(err))
		if res != nil {
			u.mu.Lock()
			u.op.lines = append(u.op.lines, strings.Split(strings.TrimRight("변경 요약:\n"+res.Change.Text(), "\n"), "\n")...)
			u.mu.Unlock()
		}
		return "동기화 완료", err
	})
}

func (u *ui) runRenew(ctx context.Context) {
	u.runOp(ctx, "인증서 갱신", false, func() (string, error) {
		_, err := u.a.RenewWith(ctx, agent.RenewOpts{Trigger: "manual"})
		u.a.Audit("ui renew", u.o.AuditArgs, agent.AuditResult(err))
		if err != nil {
			return "", err
		}
		ci, _ := u.a.CertShow()
		if ci != nil {
			return fmt.Sprintf("갱신 완료: 일련번호 %s, 만료 %s (잔여 %d일). uplink 재시작", ci.Serial, ci.NotAfter, ci.DaysLeft), nil
		}
		return "갱신 완료", nil
	})
}

// runOp 는 변경 조작을 백그라운드로 돌리며 진행을 보여 준다.
func (u *ui) runOp(ctx context.Context, title string, steps bool, fn func() (string, error)) {
	o := &op{title: title}
	if steps {
		o.steps, o.detail = map[string]string{}, map[string]string{}
	}
	u.op = o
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
			o.result = fmt.Sprintf("실패 (종료 코드 %d): %v", agent.CodeOf(err), err)
		} else {
			o.result = msg
		}
		u.mu.Unlock()
		u.a.Progress = nil
		u.poke()
	}()
}

// iiot-agent 는 엣지 배포 모듈 C15 다 (스펙 02, 구현 사양서 §4·B05·B14).
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/term"

	"github.com/myiot/iiot-agent/internal/agent"
	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/paths"
	"github.com/myiot/iiot-agent/internal/tui"
	"github.com/myiot/iiot-agent/internal/version"
)

const usage = `iiot-agent — IIoT 엣지 배포 모듈 (C15)

사용법: iiot-agent [--root DIR] [--dev] <명령> [옵션]

등록
  enroll [--site 주소] [--code 코드]                              등록 코드로 등록 + 첫 동기화. 사이트 콘솔이 준 주소와 8자 코드만
                                                                  넣는다 (비우면 묻는다. 주소는 /etc/iiot/site 가 있으면 생략)
                                                                  (10 코드 오류, 11, 12, 20, 21, 24 오답 횟수 제한, 30)
  preflight [--pack -|FILE] [--registry H --ra URL] [--json]   사전 점검 (30 = 실패 항목 있음)
  enroll --pack -|FILE [--plain-http] [--no-sync] [간격 옵션]      꾸러미로 등록 + 첫 동기화 (10, 11, 12, 20, 21, 30)
  enroll --edge ID --registry H --ra URL [--token T]              예전 방식 (토큰은 표준 입력으로도 받는다. 종료 코드 같음)
  reenroll --pack -|FILE | reenroll --site 주소 [--code 코드]      같은 ID 로 인증서 재발급 (10, 11, 12)
  unenroll [--purge] [--yes]                                      등록 해제 (33 = 확인 문구 불일치). --purge: 저널·릴리스·팩·
                                                                  명령 링크·C04 상태·로컬 버스 계정까지 지우고 명령 스위치를 끈다
조회
  status [--json] [--watch]                                       상태 (0 정상, 1 저하)
  ui [--once] [--lang ko|en]                                      관리 화면 (터미널이 아니거나 --once 면 글자로 한 번)
  cert show [--json]                                              인증서
  config show [--rendered]                                        적용 중인 엣지 설정, .env, 렌더링 결과
  logs [서비스] [-f] [--tail N]                                    에이전트(서비스 생략) 또는 컨테이너 로그
  driver ls [--json] | driver show NAME                           수집 드라이버 팩
  cmdlink ls [--json] | cmdlink show NAME                         명령 링크 팩 (B16-4)
  diag --out FILE                                                 진단 묶음 (꾸러미·토큰·키는 넣지 않는다)
변경 (감사 기록 /var/log/iiot-agent-audit.log)
  sync [--check] [--retry-failed] [--json]                        지금 동기화 (0, 20, 21, 23 / --check: 0 변경 없음, 1 변경 있음, 20)
                                                                  --json: 진행 표시 없이 변경 요약을 JSON 으로
  rollback                                                        직전 릴리스로 (0, 22, 23)
  renew [--if-due] [--rekey]                                      인증서 지금 갱신 (0, 12, 23, 24)
  endpoint set [--registry H] [--ra URL]                          사이트 주소 변경 (31 = 검증 실패)
  local cmd-switch on|off|show                                    로컬 명령 스위치, 기본 disabled (32 = 원격 세션: SSH_* 환경변수,
                                                                  부모 프로세스의 sshd, logind 원격 세션 가운데 하나라도 해당)
  driver rollback NAME                                            그 드라이버만 직전 버전으로 (22)
  driver install --file PACK.tgz --dev                            무서명 로컬 설치 (개발 빌드 전용)
  cmdlink rollback NAME                                           그 명령 링크만 직전 버전으로 (22)
  cmdlink install --file PACK.tgz --dev                           무서명 명령 링크 로컬 설치 (개발 빌드 전용)
데몬
  run                                                             systemd 가 실행
  version

공통 옵션
  --root DIR   /etc/iiot, /opt/iiot, /var/lib/iiot, /run/iiot 의 접두 디렉터리 (시험용, 환경변수 IIOT_ROOT)
  --dev        개발 모드: PEM 파일 키, 사설 CA, 평문 HTTP 레지스트리 허용 (환경변수 IIOT_DEV=1). 운영 빌드는 거부한다
`

type common struct {
	root string
	dev  bool
}

func (c *common) bind(fs *flag.FlagSet) {
	fs.StringVar(&c.root, "root", c.root, "경로 접두 디렉터리 (시험용)")
	fs.BoolVar(&c.dev, "dev", c.dev, "개발 모드")
}

func envBool(k string) bool {
	v := strings.ToLower(os.Getenv(k))
	return v == "1" || v == "true" || v == "yes"
}

func die(code int, format string, a ...interface{}) {
	fmt.Fprintf(os.Stderr, "iiot-agent: "+format+"\n", a...)
	os.Exit(code)
}

// gateFlag 는 헬스 게이트 초를 받는다. "240" 과 "240s"·"4m" 을 모두 받는다.
type gateFlag struct{ v *int }

func (g gateFlag) String() string {
	if g.v == nil {
		return "0"
	}
	return strconv.Itoa(*g.v)
}

func (g gateFlag) Set(s string) error {
	if n, err := strconv.Atoi(strings.TrimSpace(s)); err == nil {
		*g.v = n
		return nil
	}
	d, err := time.ParseDuration(strings.TrimSpace(s))
	if err != nil {
		return fmt.Errorf("초 또는 기간(240s) 이어야 한다")
	}
	*g.v = int(d.Seconds())
	return nil
}

// parseAll 은 플래그와 위치 인자가 섞여도 읽는다 (logs uplink -f).
func parseAll(fs *flag.FlagSet, args []string) []string {
	var pos []string
	for {
		if err := fs.Parse(args); err != nil {
			os.Exit(2)
		}
		args = fs.Args()
		if len(args) == 0 {
			return pos
		}
		pos = append(pos, args[0])
		args = args[1:]
	}
}

func main() {
	agent.SetDevBuild(devAllowed)
	c := common{root: os.Getenv("IIOT_ROOT"), dev: envBool("IIOT_DEV")}
	global := flag.NewFlagSet("iiot-agent", flag.ContinueOnError)
	global.Usage = func() { fmt.Fprint(os.Stderr, usage) }
	c.bind(global)
	if err := global.Parse(os.Args[1:]); err != nil {
		os.Exit(2)
	}
	args := global.Args()
	if len(args) == 0 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	cmd, rest := args[0], args[1:]
	fs := flag.NewFlagSet(cmd, flag.ExitOnError)
	c.bind(fs)

	var (
		edge, token, registry, ra, pack, out, file, code, site       string
		plainHTTP, noSync, asJSON, watch, check, retry, ifDue, rekey bool
		rendered, follow, purge, yes, once                           bool
		uiLang                                                       string
		syncIv, healthIv, certIv                                     time.Duration
		gate, keep, tail                                             int
	)
	enrollFlags := func() {
		fs.BoolVar(&plainHTTP, "plain-http", envBool("IIOT_REGISTRY_PLAIN_HTTP"), "레지스트리를 평문 HTTP 로 쓴다 (--dev 전용)")
		fs.DurationVar(&syncIv, "sync-interval", 0, "agent.yaml intervals.sync (기본 5m)")
		fs.DurationVar(&healthIv, "health-interval", 0, "agent.yaml intervals.health (기본 20s)")
		fs.DurationVar(&certIv, "cert-check-interval", 0, "agent.yaml intervals.certCheck (기본 24h)")
		fs.Var(gateFlag{&gate}, "health-gate", "agent.yaml healthGateSeconds (기본 120, 240 또는 240s)")
		fs.IntVar(&keep, "keep-releases", 0, "agent.yaml keepReleases (기본 3)")
		fs.BoolVar(&noSync, "no-sync", false, "첫 동기화를 건너뛴다")
	}
	switch cmd {
	case "enroll":
		fs.StringVar(&code, "code", "", "등록 코드 (사이트 콘솔이 발급한 8자. 비우면 묻는다)")
		fs.StringVar(&site, "site", "", "사이트 주소 (등록 코드와 같이 쓴다. IP 또는 이름, 포트 기본 8443. 비우면 /etc/iiot/site, 없으면 묻는다)")
		fs.StringVar(&pack, "pack", "", "등록 꾸러미: '-' 는 표준 입력, 아니면 파일 (성공하면 지운다)")
		fs.StringVar(&edge, "edge", "", "엣지 ID (꾸러미 없이)")
		fs.StringVar(&token, "token", "", "1회용 등록 토큰. 비우거나 '-' 이면 표준 입력에서 읽는다")
		fs.StringVar(&registry, "registry", "", "Harbor 미러 주소 (host[:port])")
		fs.StringVar(&ra, "ra", "", "등록 프록시 주소 (https://host:8443)")
		enrollFlags()
	case "preflight":
		fs.StringVar(&pack, "pack", "", "등록 꾸러미 ('-' 또는 파일. 지우지 않는다)")
		fs.StringVar(&registry, "registry", "", "레지스트리 (꾸러미 없이)")
		fs.StringVar(&ra, "ra", "", "RA (꾸러미 없이)")
		fs.BoolVar(&plainHTTP, "plain-http", envBool("IIOT_REGISTRY_PLAIN_HTTP"), "평문 HTTP 레지스트리 (--dev)")
		fs.BoolVar(&asJSON, "json", false, "JSON 출력")
	case "reenroll":
		fs.StringVar(&pack, "pack", "-", "등록 꾸러미 ('-' 또는 파일)")
		fs.StringVar(&code, "code", "", "등록 코드 (꾸러미 대신. 비우고 --site 만 주면 묻는다)")
		fs.StringVar(&site, "site", "", "사이트 주소 (등록 코드와 같이 쓴다)")
	case "unenroll":
		fs.BoolVar(&purge, "purge", false, "저널·릴리스·드라이버·명령 링크·C04 상태·로컬 버스 계정까지 지우고 명령 스위치를 끈다")
		fs.BoolVar(&yes, "yes", false, "확인 문구를 묻지 않는다 (스크립트용)")
	case "status":
		fs.BoolVar(&asJSON, "json", false, "JSON 출력")
		fs.BoolVar(&watch, "watch", false, "2초마다 다시 출력")
	case "sync":
		fs.BoolVar(&check, "check", false, "검증만 하고 바뀔 것을 보여 준다 (적용 안 함)")
		fs.BoolVar(&retry, "retry-failed", false, "실패·거부로 기록된 조합도 다시 시도")
		fs.BoolVar(&asJSON, "json", false, "변경 요약을 JSON 으로")
	case "renew":
		fs.BoolVar(&ifDue, "if-due", false, "잔여 30일 이하일 때만")
		fs.BoolVar(&rekey, "rekey", false, "새 키로 갱신")
	case "cert", "driver", "cmdlink":
		fs.BoolVar(&asJSON, "json", false, "JSON 출력")
		fs.StringVar(&file, "file", "", "driver/cmdlink install: 팩 파일 (driver.tar.gz, cmdlink.tar.gz)")
	case "config":
		fs.BoolVar(&rendered, "rendered", false, "렌더링 결과도 보인다")
	case "logs":
		fs.BoolVar(&follow, "f", false, "따라가기")
		fs.IntVar(&tail, "tail", 200, "마지막 줄 수")
	case "endpoint":
		fs.StringVar(&registry, "registry", "", "새 레지스트리 host[:port]")
		fs.StringVar(&ra, "ra", "", "새 RA https://host:port")
	case "ui":
		fs.BoolVar(&once, "once", false, "글자로 한 번 출력하고 끝낸다")
		fs.StringVar(&uiLang, "lang", "", "화면 언어 ko|en (기본 ko, 환경변수 IIOT_UI_LANG. 화면에서는 L 로 바꾼다)")
	case "diag":
		fs.StringVar(&out, "out", "", "출력 파일 (tar.gz)")
	case "local", "rollback", "run":
	case "version", "--version":
		fmt.Println(version.Version)
		return
	case "help", "-h", "--help":
		fmt.Print(usage)
		return
	default:
		die(2, "알 수 없는 명령 %q", cmd)
	}
	pos := parseAll(fs, rest)

	if c.dev && !devAllowed {
		die(2, "운영 빌드는 --dev 를 받지 않는다")
	}
	a := agent.New(paths.New(c.root), c.dev)
	if cmd != "run" {
		a.LockWait = agent.CLILockWait // CLI 는 30초까지 기다리고 못 잡으면 23 (B14 (9))
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	auditArgs := os.Args[1:]

	printStatus := func() int {
		s, err := a.Status(ctx)
		if err != nil {
			die(1, "%v", err)
		}
		if asJSON {
			b, _ := json.MarshalIndent(s, "", "  ")
			fmt.Println(string(b))
		} else {
			fmt.Print(s.Text())
		}
		if s.OK() {
			return agent.ExitOK
		}
		return agent.ExitDegraded
	}
	// audited 는 변경 명령을 감사 기록에 남기고 오류면 종료한다.
	audited := func(op string, err error) {
		a.Audit(op, auditArgs, agent.AuditResult(err))
		if err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
	}
	var stdin *bufio.Reader // 여러 번 물어도 한 독자를 쓴다 (파이프로 두 줄을 넣어도 읽힌다)
	readLine := func(prompt string) string {
		if term.IsTerminal(int(os.Stdin.Fd())) {
			fmt.Fprint(os.Stderr, prompt)
		}
		if stdin == nil {
			stdin = bufio.NewReader(os.Stdin)
		}
		line, _ := stdin.ReadString('\n')
		return strings.TrimSpace(line)
	}
	// fetchPack 은 등록 코드로 사이트에서 꾸러미를 받는다. 주소·코드가 비면 /etc/iiot/site, 그다음 사람에게 묻는다.
	fetchPack := func() (*agent.EnrollPack, error) {
		if site == "" {
			site = a.SiteHint()
		}
		if site == "" {
			site = readLine("사이트 주소 (콘솔의 등록 코드 창에 나온 값): ")
		}
		if code == "" {
			code = readLine("등록 코드: ")
		}
		fmt.Fprintf(os.Stderr, "사이트 %s 에서 등록 정보를 받는다…\n", site)
		return a.FetchPack(ctx, site, code)
	}
	enrollOpts := func() agent.EnrollOpts {
		return agent.EnrollOpts{Edge: edge, Registry: registry, RA: ra, PlainHTTP: plainHTTP, SkipSync: noSync,
			Intervals:         config.Intervals{Sync: config.Duration(syncIv), Health: config.Duration(healthIv), CertCheck: config.Duration(certIv)},
			HealthGateSeconds: gate, KeepReleases: keep}
	}
	progress := func() {
		n := map[string]int{}
		for i, s := range agent.SyncSteps {
			n[s] = i + 1
		}
		a.Progress = func(step, status, detail string) {
			if status == "start" {
				return
			}
			mark := map[string]string{"ok": "완료", "fail": "실패", "skip": "건너뜀"}[status]
			fmt.Printf("[%d/%d] %-10s %s %s\n", n[step], len(agent.SyncSteps), step, mark, detail)
		}
	}

	switch cmd {
	case "enroll":
		if pack != "" {
			if term.IsTerminal(int(os.Stdin.Fd())) && pack == "-" {
				fmt.Fprintln(os.Stderr, "등록 꾸러미(JSON)를 붙여 넣고 Ctrl-D:")
			}
			p, err := agent.ReadPack(pack, os.Stdin)
			if err != nil {
				audited("enroll", err)
			}
			fmt.Fprintf(os.Stderr, "꾸러미: %s\n", p)
			already, checks, err := a.EnrollWithPack(ctx, p, pack, enrollOpts())
			if len(checks) > 0 {
				fmt.Print(agent.PreflightText(checks))
			}
			if already && err == nil {
				fmt.Fprintln(os.Stderr, "이미 등록된 엣지다. 상태만 보여준다.")
				printStatus()
				return
			}
			audited("enroll", err)
			printStatus()
			return
		}
		if edge == "" {
			// 등록 코드: 사이트 주소와 코드만으로 등록한다 (꾸러미는 사이트에서 받아 메모리에서만 쓴다)
			if id := a.EnrolledAs(); id != "" {
				fmt.Fprintf(os.Stderr, "이 PC 는 이미 %s 로 등록돼 있다. 상태만 보여준다.\n", id)
				printStatus()
				return
			}
			p, err := fetchPack()
			if err != nil {
				audited("enroll", err)
			}
			fmt.Fprintf(os.Stderr, "등록 정보: %s\n", p)
			already, checks, err := a.EnrollWithPack(ctx, p, "-", enrollOpts())
			if len(checks) > 0 {
				fmt.Print(agent.PreflightText(checks))
			}
			if already && err == nil {
				fmt.Fprintln(os.Stderr, "이미 등록된 엣지다. 상태만 보여준다.")
				printStatus()
				return
			}
			if err != nil && agent.CodeOf(err) == agent.ExitPreflight {
				fmt.Fprintln(os.Stderr, "사전 점검을 고친 뒤 같은 코드로 다시 실행하면 된다 (코드는 등록이 끝날 때까지 5회까지 쓸 수 있다).")
			}
			audited("enroll", err)
			printStatus()
			return
		}
		o := enrollOpts()
		if token != "" && token != "-" {
			o.Token = token
		} else {
			o.TokenSource = func() (string, error) { return readLine("등록 토큰: "), nil }
		}
		already, err := a.Enroll(ctx, o)
		if already && err == nil {
			fmt.Fprintln(os.Stderr, "이미 등록된 엣지다. 상태만 보여준다.")
			printStatus()
			return
		}
		audited("enroll", err)
		printStatus()
	case "preflight":
		o := agent.PreflightOpts{Registry: registry, RA: ra, PlainHTTP: plainHTTP}
		if pack != "" {
			p, err := agent.ReadPack(pack, os.Stdin)
			if err != nil {
				die(agent.CodeOf(err), "%v", err)
			}
			o.Pack = p
		}
		checks, err := a.Preflight(ctx, o)
		if asJSON {
			b, _ := json.MarshalIndent(checks, "", "  ")
			fmt.Println(string(b))
		} else {
			fmt.Print(agent.PreflightText(checks))
		}
		if err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
	case "reenroll":
		var p *agent.EnrollPack
		var err error
		if code != "" || site != "" {
			pack = "-"
			p, err = fetchPack()
		} else {
			p, err = agent.ReadPack(pack, os.Stdin)
		}
		if err == nil {
			err = a.Reenroll(ctx, p)
			if err == nil && pack != "-" {
				os.Remove(pack)
			}
		}
		audited("reenroll", err)
		fmt.Println("인증서를 다시 발급했다.")
	case "unenroll":
		s, _ := a.Status(ctx)
		id := ""
		if s != nil {
			id = s.EdgeNodeID
		}
		confirm := id
		if !yes {
			what := "인증서·키·상태"
			if purge {
				what += "·저널·릴리스·드라이버·명령 링크·로컬 버스 계정"
			}
			fmt.Fprintf(os.Stderr, "컨테이너를 내리고 %s 를 지운다. 되돌릴 수 없다.\n", what)
			confirm = readLine(fmt.Sprintf("확인하려면 엣지 ID (%s) 를 입력한다: ", id))
		}
		audited("unenroll", a.Unenroll(ctx, purge, confirm))
		fmt.Println("등록을 해제했다.")
	case "status":
		if !watch {
			os.Exit(printStatus())
		}
		for {
			fmt.Print("\x1b[H\x1b[2J" + time.Now().Format("15:04:05") + "\n")
			printStatus()
			select {
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
			}
		}
	case "sync":
		if !asJSON {
			progress()
		}
		res, err := a.SyncWith(ctx, agent.SyncOpts{Trigger: "manual", Check: check, RetryFailed: retry})
		if res != nil {
			if asJSON {
				b, _ := json.MarshalIndent(res.Change, "", "  ")
				fmt.Println(string(b))
			} else {
				fmt.Print("변경 요약:\n" + res.Change.Text())
			}
		}
		if check {
			if err != nil {
				die(agent.CodeOf(err), "%v", err)
			}
			if res.Changed {
				fmt.Println("적용하지 않았다 (--check).")
				os.Exit(agent.ExitChanged)
			}
			return
		}
		audited("sync", err)
		printStatus()
	case "rollback":
		audited("rollback", a.Rollback(ctx))
		printStatus()
	case "renew":
		renewed, err := a.RenewWith(ctx, agent.RenewOpts{IfDue: ifDue, Rekey: rekey, Trigger: "manual"})
		audited("renew", err)
		if ci, err := a.CertShow(); err == nil {
			if renewed {
				fmt.Printf("인증서를 갱신했다: 일련번호 %s, 만료 %s (잔여 %d일)\n", ci.Serial, ci.NotAfter, ci.DaysLeft)
			} else {
				fmt.Printf("잔여 %d일: 갱신하지 않았다 (--if-due)\n", ci.DaysLeft)
			}
		}
	case "cert":
		if len(pos) == 0 || pos[0] != "show" {
			die(2, "사용: cert show [--json]")
		}
		ci, err := a.CertShow()
		if err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
		if asJSON {
			b, _ := json.MarshalIndent(ci, "", "  ")
			fmt.Println(string(b))
		} else {
			fmt.Print(ci.Text())
		}
	case "config":
		if len(pos) == 0 || pos[0] != "show" {
			die(2, "사용: config show [--rendered]")
		}
		s, err := a.ConfigShow(rendered)
		if err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
		fmt.Print(s)
	case "logs":
		svc := ""
		if len(pos) > 0 {
			svc = pos[0]
		}
		if err := a.Logs(ctx, svc, follow, tail, os.Stdout); err != nil {
			die(1, "%v", err)
		}
	case "endpoint":
		if len(pos) == 0 || pos[0] != "set" {
			die(2, "사용: endpoint set [--registry H] [--ra URL]")
		}
		audited("endpoint set", a.EndpointSet(ctx, registry, ra))
		fmt.Println("사이트 주소를 바꿨다. 다음 동기화부터 새 주소를 쓴다.")
	case "local":
		if len(pos) < 2 || pos[0] != "cmd-switch" {
			die(2, "사용: local cmd-switch on|off|show")
		}
		switch pos[1] {
		case "show":
			fmt.Println(a.CmdSwitch())
		case "on", "off":
			audited("local cmd-switch "+pos[1], a.SetCmdSwitch(pos[1] == "on", os.Getenv))
			fmt.Println(a.CmdSwitch())
		default:
			die(2, "사용: local cmd-switch on|off|show")
		}
	case "driver":
		runDriver(ctx, a, pos, asJSON, file, audited)
	case "cmdlink":
		runCmdLink(ctx, a, pos, asJSON, file, audited)
	case "ui":
		os.Exit(tui.Run(ctx, a, tui.Options{Once: once, AuditArgs: auditArgs, Lang: uiLang}))
	case "diag":
		if out == "" {
			die(2, "--out 이 필요하다")
		}
		if err := a.Diag(ctx, out); err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
		fmt.Println(out)
	case "run":
		if err := a.Run(ctx); err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
	}
}

func runDriver(ctx context.Context, a *agent.Agent, pos []string, asJSON bool, file string, audited func(string, error)) {
	sub := ""
	if len(pos) > 0 {
		sub = pos[0]
	}
	switch sub {
	case "ls":
		list, err := a.Drivers(ctx)
		if err != nil {
			die(1, "%v", err)
		}
		if asJSON {
			for i := range list {
				list[i].Manifest = nil
			}
			b, _ := json.MarshalIndent(list, "", "  ")
			fmt.Println(string(b))
			return
		}
		fmt.Printf("%-10s %-9s %-9s %-16s %s\n", "이름", "버전", "다이제스트", "검수", "상태")
		for _, d := range list {
			fmt.Printf("%-10s %-9s %-9s %-16s %s\n", d.Name, d.Version, shortDigest(d.Digest, d.Dev), fmt.Sprintf("%s(%d인)", d.Review, d.Reviewers), d.Status)
		}
		if len(list) == 0 {
			fmt.Println("(적용된 드라이버 팩 없음)")
		}
	case "show":
		if len(pos) < 2 {
			die(2, "사용: driver show NAME")
		}
		di, raw, sig, err := a.DriverShow(ctx, pos[1])
		if err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
		fmt.Printf("# %s %s (%s)\n# 서명: %s\n# 장치: %s\n", di.Name, di.Version, di.Digest, sig, strings.Join(di.Devices, ", "))
		if di.Previous != "" {
			fmt.Printf("# 직전 다이제스트: %s\n", di.Previous)
		}
		fmt.Print(raw)
	case "rollback":
		if len(pos) < 2 {
			die(2, "사용: driver rollback NAME")
		}
		audited("driver rollback", a.DriverRollback(ctx, pos[1]))
		fmt.Printf("드라이버 %s 를 직전 버전으로 되돌렸다.\n", pos[1])
	case "install":
		if file == "" {
			die(2, "사용: driver install --file PACK.tgz --dev")
		}
		what, err := a.DriverInstallDev(ctx, file)
		audited("driver install", err)
		fmt.Printf("드라이버 %s 를 설치했다 (무서명, 개발 빌드).\n", what)
	default:
		die(2, "사용: driver ls|show NAME|rollback NAME|install --file PACK.tgz --dev")
	}
}

func shortDigest(d string, dev bool) string {
	dg := strings.TrimPrefix(d, "sha256:")
	if len(dg) > 7 {
		dg = dg[:7]
	}
	if dev {
		dg += "*"
	}
	return dg
}

// runCmdLink 는 cmdlink ls|show|rollback|install 이다 (B16-4, INTERFACES-v2.3 §3).
func runCmdLink(ctx context.Context, a *agent.Agent, pos []string, asJSON bool, file string, audited func(string, error)) {
	sub := ""
	if len(pos) > 0 {
		sub = pos[0]
	}
	switch sub {
	case "ls":
		list, err := a.CmdLinks(ctx)
		if err != nil {
			die(1, "%v", err)
		}
		if asJSON {
			for i := range list {
				list[i].Manifest = nil
			}
			b, _ := json.MarshalIndent(list, "", "  ")
			fmt.Println(string(b))
			return
		}
		fmt.Printf("%-10s %-9s %-9s %-18s %-16s %s\n", "이름", "버전", "다이제스트", "검수", "cmd 상태", "장치")
		for _, l := range list {
			fmt.Printf("%-10s %-9s %-9s %-18s %-16s %s\n", l.Name, l.Version, shortDigest(l.Digest, l.Dev),
				fmt.Sprintf("%s(%d인)", l.Review, l.Reviewers), l.Status, strings.Join(l.Devices, ","))
		}
		if len(list) == 0 {
			fmt.Println("(적용된 명령 링크 팩 없음)")
		}
	case "show":
		if len(pos) < 2 {
			die(2, "사용: cmdlink show NAME")
		}
		ci, raw, sig, err := a.CmdLinkShow(ctx, pos[1])
		if err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
		fmt.Printf("# %s %s (%s)\n# 서명: %s\n# 장치: %s\n", ci.Name, ci.Version, ci.Digest, sig, strings.Join(ci.Devices, ", "))
		if ci.Previous != "" {
			fmt.Printf("# 직전 다이제스트: %s\n", ci.Previous)
		}
		fmt.Print(raw)
	case "rollback":
		if len(pos) < 2 {
			die(2, "사용: cmdlink rollback NAME")
		}
		audited("cmdlink rollback", a.CmdLinkRollback(ctx, pos[1]))
		fmt.Printf("명령 링크 %s 를 직전 버전으로 되돌렸다.\n", pos[1])
	case "install":
		if file == "" {
			die(2, "사용: cmdlink install --file PACK.tgz --dev")
		}
		what, err := a.CmdLinkInstallDev(ctx, file)
		audited("cmdlink install", err)
		fmt.Printf("명령 링크 %s 를 설치했다 (무서명, 개발 빌드).\n", what)
	default:
		die(2, "사용: cmdlink ls|show NAME|rollback NAME|install --file PACK.tgz --dev")
	}
}

// iiot-agent 는 엣지 배포 모듈 C15 다 (스펙 02).
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/myiot/iiot-agent/internal/agent"
	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/paths"
	"github.com/myiot/iiot-agent/internal/version"
)

const usage = `iiot-agent — IIoT 엣지 배포 모듈 (C15)

사용법: iiot-agent [--root DIR] [--dev] <명령> [옵션]

  enroll --edge <id> --registry <host> --ra <url> [--token <t>]   최초 등록 (토큰은 표준 입력으로도 받는다)
  status [--json]                                                  상태 (0 정상, 1 저하)
  sync                                                             즉시 동기화 (0, 20, 21)
  rollback                                                         직전 릴리스로 복귀 (0, 22)
  renew                                                            인증서 즉시 갱신 (0, 12)
  diag --out <file>                                                진단 묶음
  run                                                              데몬 (systemd 가 실행)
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

func main() {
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
		edge      = ""
		token     = ""
		registry  = ""
		ra        = ""
		plainHTTP = false
		syncIv    time.Duration
		healthIv  time.Duration
		certIv    time.Duration
		gate      = 0
		keep      = 0
		noSync    = false
		asJSON    = false
		out       = ""
	)
	switch cmd {
	case "enroll":
		fs.StringVar(&edge, "edge", "", "엣지 ID")
		fs.StringVar(&token, "token", "", "1회용 등록 토큰. 비우거나 '-' 이면 표준 입력에서 읽는다")
		fs.StringVar(&registry, "registry", "", "Harbor 미러 주소 (host[:port])")
		fs.StringVar(&ra, "ra", "", "등록 프록시 주소 (https://host:8443)")
		fs.BoolVar(&plainHTTP, "plain-http", envBool("IIOT_REGISTRY_PLAIN_HTTP"), "레지스트리를 평문 HTTP 로 쓴다 (--dev 전용)")
		fs.DurationVar(&syncIv, "sync-interval", 0, "agent.yaml intervals.sync (기본 5m)")
		fs.DurationVar(&healthIv, "health-interval", 0, "agent.yaml intervals.health (기본 20s)")
		fs.DurationVar(&certIv, "cert-check-interval", 0, "agent.yaml intervals.certCheck (기본 24h)")
		fs.IntVar(&gate, "health-gate", 0, "agent.yaml healthGateSeconds (기본 120)")
		fs.IntVar(&keep, "keep-releases", 0, "agent.yaml keepReleases (기본 3)")
		fs.BoolVar(&noSync, "no-sync", false, "첫 동기화를 건너뛴다")
	case "status":
		fs.BoolVar(&asJSON, "json", false, "JSON 출력")
	case "diag":
		fs.StringVar(&out, "out", "", "출력 파일 (tar.gz)")
	case "sync", "rollback", "renew", "run":
	case "version", "--version":
		fmt.Println(version.Version)
		return
	case "help", "-h", "--help":
		fmt.Print(usage)
		return
	default:
		die(2, "알 수 없는 명령 %q", cmd)
	}
	fs.Parse(rest)

	if c.dev && !devAllowed {
		die(2, "운영 빌드는 --dev 를 받지 않는다")
	}
	a := agent.New(paths.New(c.root), c.dev)
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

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
	finish := func(err error) {
		if err != nil {
			die(agent.CodeOf(err), "%v", err)
		}
	}

	switch cmd {
	case "enroll":
		o := agent.EnrollOpts{Edge: edge, Registry: registry, RA: ra, PlainHTTP: plainHTTP, SkipSync: noSync,
			Intervals:         config.Intervals{Sync: config.Duration(syncIv), Health: config.Duration(healthIv), CertCheck: config.Duration(certIv)},
			HealthGateSeconds: gate, KeepReleases: keep}
		if token != "" && token != "-" {
			o.Token = token
		} else {
			o.TokenSource = func() (string, error) {
				if fi, _ := os.Stdin.Stat(); fi != nil && fi.Mode()&os.ModeCharDevice != 0 {
					fmt.Fprint(os.Stderr, "등록 토큰: ")
				}
				line, err := bufio.NewReader(os.Stdin).ReadString('\n')
				if err != nil && line == "" {
					return "", nil
				}
				return strings.TrimSpace(line), nil
			}
		}
		already, err := a.Enroll(ctx, o)
		if already && err == nil {
			fmt.Fprintln(os.Stderr, "이미 등록된 엣지다. 상태만 보여준다.")
			printStatus()
			return
		}
		finish(err)
		printStatus()
	case "status":
		os.Exit(printStatus())
	case "sync":
		finish(a.Sync(ctx))
		printStatus()
	case "rollback":
		finish(a.Rollback(ctx))
		printStatus()
	case "renew":
		_, err := a.Renew(ctx, true)
		finish(err)
		fmt.Println("인증서를 갱신했다.")
	case "diag":
		if out == "" {
			die(2, "--out 이 필요하다")
		}
		finish(a.Diag(ctx, out))
		fmt.Println(out)
	case "run":
		finish(a.Run(ctx))
	}
}

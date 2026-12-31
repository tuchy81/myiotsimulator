// Package agent 는 C15 배포 에이전트의 동작이다 (스펙 02 §6).
package agent

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"syscall"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/paths"
	"github.com/myiot/iiot-agent/internal/state"
	"github.com/myiot/iiot-agent/internal/version"
)

// 종료 코드 (스펙 02 §4).
const (
	ExitOK           = 0
	ExitDegraded     = 1
	ExitToken        = 10 // 토큰 오류
	ExitIDMismatch   = 11 // ID 불일치
	ExitPKI          = 12 // PKI 불가
	ExitBundle       = 20 // 번들 오류 (받기, 서명, 정책, 설정 검증, 레지스트리 불가)
	ExitApply        = 21 // 적용 실패 (헬스 게이트 미통과 → 롤백)
	ExitRollback     = 22 // 롤백 불가
	ExitBusy         = 23 // 다른 작업 진행 중 (잠금 30초 대기 실패, B14 (9))
	ExitRateLimit    = 24 // EST 갱신 횟수 제한 (HTTP 429)
	ExitPreflight    = 30 // 사전 점검 실패
	ExitEndpoint     = 31 // 새 주소 검증 실패
	ExitRemote       = 32 // 원격 세션에서 로컬 명령 스위치 조작
	ExitConfirm      = 33 // 확인 문구 불일치
	ExitChanged      = 1  // sync --check: 바뀔 것이 있다
	CLILockWait      = 30 * time.Second
	UplinkService    = "uplink" // 인증서 갱신 뒤 재시작할 서비스 (스펙 02 §6.6)
	unhealthyRestart = 2        // 연속 unhealthy 횟수. 스펙 02 §6.5는 3회지만 S2-07(90초 이내)을 지키려고 2회로 낮췄다 (README 8장)
)

type ExitError struct {
	Code int
	Err  error
}

func (e *ExitError) Error() string { return e.Err.Error() }
func (e *ExitError) Unwrap() error { return e.Err }

func exitErr(code int, format string, a ...interface{}) *ExitError {
	return &ExitError{Code: code, Err: fmt.Errorf(format, a...)}
}

// CodeOf 는 오류에서 종료 코드를 꺼낸다.
func CodeOf(err error) int {
	if err == nil {
		return 0
	}
	var e *ExitError
	if errors.As(err, &e) {
		return e.Code
	}
	return 1
}

type Agent struct {
	P      paths.Paths
	Dev    bool
	Docker dockerx.Docker
	Log    *log.Logger
	Now    func() time.Time
	// Registry 는 시험에서 바꿔 끼운다. nil 이면 agent.yaml 로 만든다.
	Registry func(cfg *config.Agent) (*oci.Client, error)
	// HealthPoll 은 재시작 뒤 헬스를 다시 볼 때의 간격이다.
	HealthPoll time.Duration
	// LockWait 는 잠금을 기다리는 시간이다. 0 이면 끝까지 기다린다 (데몬). CLI 는 30초 (B14 (9)).
	LockWait time.Duration
	// RemoteProbe 는 `local cmd-switch` 의 원격 세션 판별 입력이다 (비면 /proc, /run, 자기 PID). 시험에서 바꾼다.
	RemoteProbe RemoteProbe
	// Progress 가 있으면 동기화 단계를 알린다 (sync 출력, ui 단계 목록).
	Progress func(step, status, detail string)
	// Stdin 은 확인 문구·꾸러미를 읽는 곳이다 (시험에서 바꾼다). nil 이면 os.Stdin.
	Stdin *os.File

	mu        sync.Mutex
	unhealthy map[string]int // 서비스별 연속 unhealthy 횟수
	cpuPrev   [2]uint64      // total, idle
}

func New(p paths.Paths, dev bool) *Agent {
	return &Agent{P: p, Dev: dev, Docker: &dockerx.CLI{}, Log: log.New(os.Stderr, "", log.LstdFlags), Now: time.Now,
		HealthPoll: 2 * time.Second, unhealthy: map[string]int{}}
}

func (a *Agent) logf(format string, v ...interface{}) { a.Log.Printf(format, v...) }

// lock 은 상태를 바꾸는 작업(동기화, 적용, 롤백, 갱신)을 직렬화한다. 데몬과 CLI 가 /run/iiot/agent.lock 을 같이 잠근다 (B14 (9)).
// block=false 면 한 번만 시도한다. block=true 면 LockWait 만큼 기다리고 (0 이면 끝까지), 못 잡으면 종료 23.
func (a *Agent) lock(block bool) (func(), error) {
	if err := os.MkdirAll(filepath.Dir(a.P.LockFile()), 0o755); err != nil {
		return nil, exitErr(ExitBusy, "잠금 디렉터리: %v", err)
	}
	f, err := os.OpenFile(a.P.LockFile(), os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, exitErr(ExitBusy, "잠금 파일: %v", err)
	}
	try := func() bool { return syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) == nil }
	ok := try()
	if !ok && block {
		if a.LockWait <= 0 {
			ok = syscall.Flock(int(f.Fd()), syscall.LOCK_EX) == nil
		} else {
			a.logf("다른 작업이 진행 중이다. 최대 %s 기다린다", a.LockWait)
			deadline := time.Now().Add(a.LockWait)
			for !ok && time.Now().Before(deadline) {
				time.Sleep(200 * time.Millisecond)
				ok = try()
			}
		}
	}
	if !ok {
		f.Close()
		return nil, exitErr(ExitBusy, "다른 작업 진행 중 (%s 잠금을 잡지 못했다)", a.P.LockFile())
	}
	return func() { syscall.Flock(int(f.Fd()), syscall.LOCK_UN); f.Close() }, nil
}

func (a *Agent) progress(step, status, detail string) {
	if a.Progress != nil {
		a.Progress(step, status, detail)
	}
}

// loadState 는 state.json 을 읽는다. 에이전트 버전이 바뀌었으면 거부·실패 기록을 지운다 (다음 저장 때 기록된다).
func (a *Agent) loadState() (*state.State, error) {
	st, err := state.Load(a.P.StateFile())
	if err != nil {
		return nil, err
	}
	if st.OnAgentVersion(version.Version) {
		a.logf("에이전트 버전이 %s 로 바뀌어 거부·실패 기록을 지웠다 (다시 시도한다)", version.Version)
	}
	return st, nil
}
func (a *Agent) saveState(s *state.State) {
	if err := s.Save(a.P.StateFile()); err != nil {
		a.logf("state.json 저장 실패: %v", err)
	}
}

// loadConfig 는 agent.yaml 을 읽고 개발 전용 설정이 --dev 없이 쓰이지 않게 막는다.
func (a *Agent) loadConfig() (*config.Agent, error) {
	cfg, err := config.Load(a.P.AgentYAML())
	if err != nil {
		return nil, err
	}
	if (cfg.Dev || cfg.RegistryPlainHTTP) && !a.Dev {
		return nil, fmt.Errorf("agent.yaml 은 개발 모드 등록이다. --dev 없이 실행할 수 없다")
	}
	return cfg, nil
}

// LoadCert 는 엣지 인증서를 읽는다. 본문은 로그에 쓰지 않는다.
func (a *Agent) LoadCert() (*x509.Certificate, error) {
	b, err := os.ReadFile(a.P.EdgeCrt())
	if err != nil {
		return nil, err
	}
	blk, _ := pem.Decode(b)
	if blk == nil {
		return nil, fmt.Errorf("edge.crt: no PEM block")
	}
	return x509.ParseCertificate(blk.Bytes)
}

func (a *Agent) certDaysLeft(c *x509.Certificate) int {
	d := c.NotAfter.Sub(a.Now())
	if d < 0 {
		return int(d.Hours()/24) - 1
	}
	return int(d.Hours() / 24)
}

func (a *Agent) roots() (*x509.CertPool, error) {
	b, err := os.ReadFile(a.P.CARoots())
	if err != nil {
		return nil, fmt.Errorf("신뢰 앵커 %s 를 읽을 수 없다: %w", a.P.CARoots(), err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(b) {
		return nil, fmt.Errorf("%s 에 인증서가 없다", a.P.CARoots())
	}
	return pool, nil
}

// registry 는 agent.yaml 의 레지스트리 클라이언트를 만든다. 평문 HTTP 는 --dev 에서만 쓴다.
func (a *Agent) registry(cfg *config.Agent) (*oci.Client, error) {
	if a.Registry != nil {
		return a.Registry(cfg)
	}
	c := &oci.Client{PlainHTTP: cfg.RegistryPlainHTTP && a.Dev}
	tc := &tls.Config{MinVersion: tls.VersionTLS12}
	if !c.PlainHTTP {
		// 시스템 루트 + 골든 이미지의 PKI 루트
		pool, _ := x509.SystemCertPool()
		if pool == nil {
			pool = x509.NewCertPool()
		}
		if b, err := os.ReadFile(a.P.CARoots()); err == nil {
			pool.AppendCertsFromPEM(b)
		}
		tc.RootCAs = pool
	}
	c.HTTP = &http.Client{Timeout: 60 * time.Second, Transport: &http.Transport{TLSClientConfig: tc, Proxy: http.ProxyFromEnvironment}}
	c.Username, c.Password = os.Getenv("IIOT_REGISTRY_USER"), os.Getenv("IIOT_REGISTRY_PASSWORD")
	return c, nil
}

func (a *Agent) project() dockerx.Project { return dockerx.Project{Dir: a.P.Current()} }

// pointCurrent 는 /opt/iiot/current 링크를 원자적으로 바꾼다. digest 가 비면 링크를 지운다.
func (a *Agent) pointCurrent(digest string) error {
	cur := a.P.Current()
	if digest == "" {
		err := os.Remove(cur)
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	tmp := cur + ".new"
	os.Remove(tmp)
	// 상대 링크: releases/{digest}
	if err := os.Symlink("releases/"+digest, tmp); err != nil {
		return err
	}
	return os.Rename(tmp, cur)
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	select {
	case <-ctx.Done():
		return false
	case <-time.After(d):
		return true
	}
}

package agent

import (
	"context"
	"fmt"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
)

// 로컬 버스 SIGHUP 재적재 (B16-7, D-3, INTERFACES-v2.3 §6).
//
// render/localbus (드라이버 ACL·계정, 기본 계정 c03·c04·c05) 가 바뀌면 localbus 를 재시작하지 않고 `docker kill -s HUP` 을 보낸다.
// 로컬 버스 이미지의 PID 1 셸이 localbus-render 로 passwd·acl 을 다시 만들고 mosquitto 에 SIGHUP 을 넘긴다.
// 그 뒤 10초 안에 새 드라이버 계정으로 붙어 본다:
//   docker exec <localbus> mosquitto_sub -h 127.0.0.1 -u c01-{name} -P <비밀번호> -t 'local/v1/raw/#' -C 1 -W 2
// 종료 코드 0(받음)·27(시간 초과 = 접속은 됐다)은 성공, 5(인증 실패) 등은 다시 시도한다.
// 끝내 안 되면 그때만 restart localbus 로 대체하고 경고를 남긴다. S3-19: 드라이버를 추가해도 다른 컨테이너 재시작 0.
// 재시작까지 실패하면 오류를 돌려주고, 부른 쪽(apply)이 fail() 로 실패를 기록하고 되돌린다 (감사 B-02).
// SIGHUP 은 compose up 앞에서 보낸다: 그때 current 링크는 이미 새 릴리스를 가리킨다.

// localbusAccountService 는 기본 계정을 쓰는 번들 서비스다 (감사 A-02, AUDIT-2026-12-31 §5.1).
var localbusAccountService = map[string]string{"c03": UplinkService, "c04": "cmd", "c05": "health"}

const (
	LocalbusService    = "localbus"
	localbusVerifyWait = 10 * time.Second
	mosqSubTimeoutCode = 27
)

// LocalbusVerifyWait 는 시험에서 줄인다.
var LocalbusVerifyWait = localbusVerifyWait

// reloadLocalbus 는 바뀐 로컬 버스 설정을 SIGHUP 으로 다시 읽게 한다. accounts 는 접속을 확인할 새 드라이버 계정 이름이다.
// start 뒤에 (다시) 시작된 localbus 는 이미 새 파일을 읽었으므로 아무것도 하지 않는다.
func (a *Agent) reloadLocalbus(ctx context.Context, cfg *config.Agent, start time.Time, accounts []string) error {
	cs, err := a.Docker.Containers(ctx)
	if err != nil {
		return err
	}
	id := ""
	for _, c := range cs {
		if c.Service == LocalbusService && c.State == "running" {
			if !c.StartedAt.Before(start) {
				return nil
			}
			id = c.ID
		}
	}
	if id == "" {
		return nil
	}
	reason := ""
	if err := a.Docker.Signal(ctx, id, "HUP"); err != nil {
		reason = "SIGHUP: " + err.Error()
	} else {
		a.logf("로컬 버스 설정이 바뀌어 localbus 에 SIGHUP 을 보냈다 (재시작하지 않는다)")
		reason = a.verifyLocalbus(ctx, id, accounts)
	}
	if reason == "" {
		return nil
	}
	a.logf("경고: 로컬 버스 SIGHUP 재적재를 확인하지 못했다 (%s). localbus 를 재시작한다", reason)
	if err := a.Docker.Restart(ctx, id); err != nil {
		return err
	}
	return a.waitHealthy(ctx, cfg)
}

// verifyLocalbus 는 새 계정마다 접속을 확인한다. 실패 이유를 돌려준다 (성공이면 "").
func (a *Agent) verifyLocalbus(ctx context.Context, id string, accounts []string) string {
	deadline := a.Now().Add(LocalbusVerifyWait)
	poll := a.HealthPoll
	if poll > 500*time.Millisecond {
		poll = 500 * time.Millisecond
	}
	for _, n := range accounts {
		pw, err := a.localbusPassword(n)
		if err != nil {
			return err.Error()
		}
		for {
			code, out, err := a.Docker.Exec(ctx, id, "mosquitto_sub", "-h", "127.0.0.1", "-u", "c01-"+n, "-P", pw,
				"-t", "local/v1/raw/#", "-C", "1", "-W", "2")
			if err == nil && (code == 0 || code == mosqSubTimeoutCode) {
				break
			}
			if a.Now().After(deadline) {
				if err != nil {
					return fmt.Sprintf("c01-%s: %v", n, err)
				}
				return fmt.Sprintf("c01-%s: mosquitto_sub exit %d %s", n, code, firstLine(out))
			}
			if !sleepCtx(ctx, poll) {
				return ctx.Err().Error()
			}
		}
	}
	return ""
}

func firstLine(b []byte) string {
	for i, c := range b {
		if c == '\n' {
			return string(b[:i])
		}
	}
	if len(b) > 200 {
		return string(b[:200])
	}
	return string(b)
}

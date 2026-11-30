package agent

import (
	"context"
	"os"
	"time"
)

// Run 은 데몬 루프다: 동기화(5분), 헬스(30초), 인증서 확인(24시간). 간격은 agent.yaml 에서 읽는다.
// 등록 전에는 대기만 한다 (스펙 02 §8).
func (a *Agent) Run(ctx context.Context) error {
	waited := false
	for {
		_, e1 := os.Stat(a.P.AgentYAML())
		_, e2 := os.Stat(a.P.EdgeCrt())
		if e1 == nil && e2 == nil {
			break
		}
		if !waited {
			a.logf("등록되지 않았다. `iiot-agent enroll` 을 기다린다")
			waited = true
		}
		if !sleepCtx(ctx, 5*time.Second) {
			return nil
		}
	}
	cfg, err := a.loadConfig()
	if err != nil {
		return err
	}
	a.logf("iiot-agent 시작: edge=%s sync=%s health=%s certCheck=%s", cfg.EdgeNodeID,
		cfg.Intervals.Sync.D(), cfg.Intervals.Health.D(), cfg.Intervals.CertCheck.D())

	// 헬스 감시는 따로 돈다. 동기화가 오래 걸려도 지표 파일은 계속 갱신된다
	go func() {
		t := time.NewTicker(cfg.Intervals.Health.D())
		defer t.Stop()
		for {
			if err := a.HealthTick(ctx); err != nil {
				a.logf("헬스 감시: %v", err)
			}
			select {
			case <-ctx.Done():
				return
			case <-t.C:
			}
		}
	}()

	nextSync, nextCert := time.Now(), time.Now()
	for {
		now := time.Now()
		if !now.Before(nextCert) {
			nextCert = now.Add(cfg.Intervals.CertCheck.D())
			if _, err := a.Renew(ctx, false); err != nil {
				// 503 이면 5분 뒤, 그 밖에는 다음 확인 때 다시 시도한다 (스펙 00 §7, 스펙 02 §6.6)
				if IsPKIUnavailable(err) && cfg.Intervals.CertCheck.D() > 5*time.Minute {
					nextCert = now.Add(5 * time.Minute)
				}
			}
		}
		if !now.Before(nextSync) {
			nextSync = now.Add(cfg.Intervals.Sync.D())
			if err := a.Sync(ctx); err != nil {
				a.logf("동기화 결과: %v", err)
			}
		}
		wake := nextSync
		if nextCert.Before(wake) {
			wake = nextCert
		}
		d := time.Until(wake)
		if d < 200*time.Millisecond {
			d = 200 * time.Millisecond
		}
		if !sleepCtx(ctx, d) {
			a.logf("iiot-agent 종료")
			return nil
		}
	}
}

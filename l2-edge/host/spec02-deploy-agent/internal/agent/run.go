package agent

import (
	"context"
	"os"
	"time"
)

// Run 은 데몬 루프다: 동기화(5분), 헬스(20초), 인증서 확인(24시간). 간격은 agent.yaml 에서 읽는다.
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

	// 첫 동기화는 바로 한다 (전원 재투입 뒤 복구). 그 뒤 다음 자동 동기화 = 마지막 동기화(수동 포함) 종료 + 간격 (B14 (9)).
	// 수동 동기화는 다른 프로세스(CLI)라 state.json 의 lastSyncEndTs 로 알아챈다. 그래서 최대 5초마다 깨어 다시 본다.
	syncIv := cfg.Intervals.Sync.D()
	first := true
	nextCert := time.Now()
	for {
		now := time.Now()
		if !now.Before(nextCert) {
			nextCert = now.Add(cfg.Intervals.CertCheck.D())
			if _, err := a.RenewWith(ctx, RenewOpts{IfDue: true, Trigger: "auto"}); err != nil {
				// 503 이면 5분 뒤, 그 밖에는 다음 확인 때 다시 시도한다 (스펙 00 §7, 스펙 02 §6.6)
				if IsPKIUnavailable(err) && cfg.Intervals.CertCheck.D() > 5*time.Minute {
					nextCert = now.Add(5 * time.Minute)
				}
			}
		}
		nextSync := a.NextAutoSync(syncIv)
		if first || !now.Before(nextSync) {
			o := SyncOpts{Trigger: "auto"}
			if !first {
				// 잠금을 기다리는 동안 수동 동기화가 끝났으면 건너뛴다
				o.MinGap = syncIv - time.Second
			}
			first = false
			if res, err := a.SyncWith(ctx, o); err != nil {
				a.logf("동기화 결과: %v", err)
			} else if res != nil && res.Skipped {
				a.logf("수동 동기화가 방금 끝났다. 자동 동기화를 미룬다")
			}
			nextSync = a.NextAutoSync(syncIv)
		}
		wake := nextSync
		if nextCert.Before(wake) {
			wake = nextCert
		}
		d := time.Until(wake)
		if d > 5*time.Second {
			d = 5 * time.Second
		}
		if d < 200*time.Millisecond {
			d = 200 * time.Millisecond
		}
		if !sleepCtx(ctx, d) {
			a.logf("iiot-agent 종료")
			return nil
		}
	}
}

// NextAutoSync 는 데몬의 다음 자동 동기화 시각이다: 마지막 동기화 종료 + 간격. 기록이 없으면 지금.
func (a *Agent) NextAutoSync(interval time.Duration) time.Time {
	st, err := a.loadState()
	if err != nil || st.LastSyncEndTs == 0 {
		return a.Now()
	}
	return time.UnixMilli(st.LastSyncEndTs).Add(interval)
}

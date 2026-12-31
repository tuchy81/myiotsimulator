package agent

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/state"
)

// B14 (3)(9) 시험: 잠금, sync --check/--retry-failed, 자동 주기 재설정, renew, 429, 감사, 꾸러미 등록, preflight, endpoint, cmd-switch, unenroll, reenroll.

// S2-29: 다른 작업이 잠금을 쥐고 있으면 CLI 는 기다렸다가 못 잡으면 23. 두 적용이 겹치지 않는다.
func TestLockBusy(t *testing.T) {
	e, _, _ := running(t)
	other := New(e.a.P, true)
	unlock, err := other.lock(true)
	if err != nil {
		t.Fatal(err)
	}
	e.a.LockWait = 300 * time.Millisecond
	ups := len(e.d.ups)
	t0 := time.Now()
	_, err = e.a.SyncWith(context.Background(), SyncOpts{Trigger: "manual"})
	if CodeOf(err) != ExitBusy || time.Since(t0) < 250*time.Millisecond || len(e.d.ups) != ups {
		t.Fatalf("want 23 after wait, got %v (%s)", err, time.Since(t0))
	}
	if _, err := e.a.RenewWith(context.Background(), RenewOpts{}); CodeOf(err) != ExitBusy {
		t.Fatalf("renew: want 23, got %v", err)
	}
	if err := e.a.Rollback(context.Background()); CodeOf(err) != ExitBusy {
		t.Fatalf("rollback: want 23, got %v", err)
	}
	// 기다리는 동안 풀리면 실행한다
	go func() { time.Sleep(200 * time.Millisecond); unlock() }()
	e.a.LockWait = 5 * time.Second
	if _, err := e.a.SyncWith(context.Background(), SyncOpts{Trigger: "manual"}); err != nil {
		t.Fatalf("after unlock: %v", err)
	}
	if _, err := os.Stat(e.a.P.LockFile()); err != nil || !strings.HasSuffix(e.a.P.LockFile(), "run/iiot/agent.lock") {
		t.Fatalf("lock file %s: %v", e.a.P.LockFile(), err)
	}
}

// S2-32: sync --check 는 변경 목록만 보여 주고 컨테이너를 건드리지 않는다. 0 변경 없음 / 1 변경 있음.
func TestSyncCheck(t *testing.T) {
	e, b, cfg := running(t)
	res, err := e.a.SyncWith(context.Background(), SyncOpts{Check: true})
	if err != nil || res.Changed {
		t.Fatalf("no change: %+v %v", res, err)
	}
	e.pushBundle("ring-25", compose("v2"), "1.0.0", true)
	e.pushConfig(edgeConfig(edge, "ring-25", "core, conn-opcua, cmd"), true)
	stBefore, _ := os.ReadFile(e.a.P.StateFile())
	ups, restarts := len(e.d.ups), len(e.d.restarted)
	res, err = e.a.SyncWith(context.Background(), SyncOpts{Check: true})
	if err != nil || !res.Changed {
		t.Fatalf("change: %+v %v", res, err)
	}
	if len(e.d.ups) != ups || len(e.d.restarted) != restarts || e.d.pulls != 1 {
		t.Fatalf("check touched containers: ups %d→%d", ups, len(e.d.ups))
	}
	stAfter, _ := os.ReadFile(e.a.P.StateFile())
	if !bytes.Equal(stBefore, stAfter) || e.current() != b {
		t.Fatal("check changed state")
	}
	txt := res.Change.Text()
	if !strings.Contains(txt, "공통 번들") || !strings.Contains(txt, "프로파일 추가") || !strings.Contains(txt, "cmd") {
		t.Fatalf("summary:\n%s", txt)
	}
	if s := e.state(); s.ConfigRev != cfg {
		t.Fatal("config applied")
	}
	// 서명 없는 번들 → --check 도 20
	e.pushBundle("ring-25", compose("v3"), "1.0.0", false)
	if _, err := e.a.SyncWith(context.Background(), SyncOpts{Check: true}); CodeOf(err) != ExitBundle {
		t.Fatalf("want 20, got %v", err)
	}
}

// sync --retry-failed: 헬스 게이트에 실패한 조합도 다시 시도한다.
func TestSyncRetryFailed(t *testing.T) {
	e, _, _ := running(t)
	e.d.failMarker = "v2-flaky"
	bad := e.pushBundle("ring-25", compose("v2-flaky"), "1.0.0", true)
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitApply {
		t.Fatal(err)
	}
	e.d.failMarker = ""
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle {
		t.Fatalf("plain sync must not retry: %v", err)
	}
	if _, err := e.a.SyncWith(context.Background(), SyncOpts{Trigger: "manual", RetryFailed: true}); err != nil {
		t.Fatal(err)
	}
	if s := e.state(); s.DeployRev != bad || s.State != state.Running || len(s.Failed) != 0 {
		t.Fatalf("%+v", s)
	}
}

// 수동 동기화 뒤 데몬의 다음 자동 동기화 = 그 시점 + 간격. 데몬이 잠금을 기다린 사이 수동 동기화가 끝났으면 건너뛴다.
func TestManualSyncResetsAutoTimer(t *testing.T) {
	e, _, _ := running(t)
	if _, err := e.a.SyncWith(context.Background(), SyncOpts{Trigger: "manual"}); err != nil {
		t.Fatal(err)
	}
	s := e.state()
	if s.LastSyncEndTs == 0 || len(s.SyncHistory) < 2 || s.SyncHistory[len(s.SyncHistory)-1].Trigger != "manual" {
		t.Fatalf("%+v", s.SyncHistory)
	}
	next := e.a.NextAutoSync(5 * time.Minute)
	if d := next.Sub(time.UnixMilli(s.LastSyncEndTs)); d != 5*time.Minute {
		t.Fatalf("next %s", d)
	}
	ups := len(e.d.ups)
	res, err := e.a.SyncWith(context.Background(), SyncOpts{Trigger: "auto", MinGap: time.Minute})
	if err != nil || !res.Skipped || len(e.d.ups) != ups {
		t.Fatalf("auto right after manual must skip: %+v %v", res, err)
	}
}

// S2-30: 잔여 300일 넘는 인증서도 renew 는 지금 갱신한다. 새 일련번호, uplink 재시작. --if-due 는 하지 않는다.
// S2-31: 1시간 안에 4번째 → 24, 기존 인증서 유지.
func TestRenewImmediateAndRateLimit(t *testing.T) {
	e, _, _ := running(t)
	old, _ := e.a.LoadCert()
	if renewed, err := e.a.RenewWith(context.Background(), RenewOpts{IfDue: true}); err != nil || renewed {
		t.Fatalf("if-due: %v %v", renewed, err)
	}
	for i := 1; i <= 3; i++ {
		e.d.restarted = nil
		renewed, err := e.a.RenewWith(context.Background(), RenewOpts{Trigger: "manual"})
		if err != nil || !renewed {
			t.Fatalf("renew %d: %v", i, err)
		}
		cur, _ := e.a.LoadCert()
		if cur.SerialNumber.Cmp(old.SerialNumber) == 0 {
			t.Fatal("serial not changed")
		}
		old = cur
		if len(e.d.restarted) != 1 || e.d.restarted[0] != "id-uplink" {
			t.Fatalf("uplink restart: %v", e.d.restarted)
		}
	}
	_, err := e.a.RenewWith(context.Background(), RenewOpts{Trigger: "manual"})
	if CodeOf(err) != ExitRateLimit {
		t.Fatalf("4th renew: want 24, got %v", err)
	}
	cur, _ := e.a.LoadCert()
	if cur.SerialNumber.Cmp(old.SerialNumber) != 0 {
		t.Fatal("certificate replaced after 429")
	}
	s := e.state()
	if last := s.RenewHistory[len(s.RenewHistory)-1]; last.Result != "rate_limited" {
		t.Fatalf("%+v", last)
	}
}

// renew --rekey: 새 키로 갱신. 실패하면 이전 키로 되돌린다.
func TestRenewRekey(t *testing.T) {
	e, _, _ := running(t)
	k0, _ := os.ReadFile(e.a.P.EdgeKey())
	if _, err := e.a.RenewWith(context.Background(), RenewOpts{Rekey: true}); err != nil {
		t.Fatal(err)
	}
	k1, _ := os.ReadFile(e.a.P.EdgeKey())
	if bytes.Equal(k0, k1) {
		t.Fatal("key not changed")
	}
	e.est.SetPKIDown(true)
	if _, err := e.a.RenewWith(context.Background(), RenewOpts{Rekey: true}); CodeOf(err) != ExitPKI {
		t.Fatal(err)
	}
	k2, _ := os.ReadFile(e.a.P.EdgeKey())
	if !bytes.Equal(k1, k2) {
		t.Fatal("key not restored after failure")
	}
}

// 감사 기록과 lastLocalOp (INTERFACES §2).
func TestAuditAndLastLocalOp(t *testing.T) {
	e, _, _ := running(t)
	e.a.HealthTick(context.Background())
	e.a.Audit("sync", []string{"sync", "--token", "secret-tok", "--token=x2"}, AuditResult(nil))
	raw, _ := os.ReadFile(e.a.P.AuditLog())
	var en AuditEntry
	if err := json.Unmarshal(bytes.TrimSpace(raw), &en); err != nil {
		t.Fatalf("%v: %s", err, raw)
	}
	if en.Op != "sync" || en.Result != "ok" || en.User == "" || en.Ts == "" || strings.Contains(string(raw), "secret-tok") || strings.Contains(string(raw), "x2") {
		t.Fatalf("%s", raw)
	}
	m := map[string]interface{}{}
	b, _ := os.ReadFile(e.a.P.MetricsFile())
	json.Unmarshal(b, &m)
	if op, _ := m["lastLocalOp"].(string); !strings.Contains(op, " sync ok") {
		t.Fatalf("metrics lastLocalOp: %s", b)
	}
	e.a.HealthTick(context.Background())
	b, _ = os.ReadFile(e.a.P.MetricsFile())
	if !strings.Contains(string(b), `"lastLocalOp":`) {
		t.Fatalf("health tick dropped lastLocalOp: %s", b)
	}
	e.a.Audit("renew", nil, AuditResult(exitErr(ExitRateLimit, "rate")))
	raw, _ = os.ReadFile(e.a.P.AuditLog())
	if !strings.Contains(string(raw), `"result":"exit 24: rate"`) {
		t.Fatalf("%s", raw)
	}
}

func (e *env) pack(token string) *EnrollPack {
	b, _ := os.ReadFile(e.a.P.CARoots())
	blk, _ := pem.Decode(b)
	h := sha256.Sum256(blk.Bytes)
	return &EnrollPack{V: 1, EdgeNodeID: edge, GroupID: "HHI-D01-P03", Registry: e.reg.Host(), RA: e.estURL, RaCaSha256: hex.EncodeToString(h[:]),
		Token: token, ExpiresAt: time.Now().Add(time.Hour).UnixMilli()}
}

// S2-18: raCaSha256 변조 → 중단(30), 토큰 미소모. 꾸러미 파일은 성공 직후 지운다. hosts 관리 구역. 토큰은 디스크에 없다.
func TestEnrollWithPack(t *testing.T) {
	e := newEnv(t)
	e.pushConfig(edgeConfig(edge, "ring-25", "core, conn-opcua"), true)
	e.pushBundle("ring-25", compose("v1"), "1.0.0", true)
	e.est.AddToken("pack-tok-1", edge, 0, 0)
	opts := EnrollOpts{PlainHTTP: true, HealthGateSeconds: 1}

	bad := e.pack("pack-tok-1")
	bad.RaCaSha256 = strings.Repeat("ab", 32)
	if _, _, err := e.a.EnrollWithPack(context.Background(), bad, "-", opts); CodeOf(err) != ExitPreflight {
		t.Fatalf("tampered: want 30, got %v", err)
	}
	if _, used := e.est.Counts(); used == 0 {
		t.Fatal("no tokens?")
	}
	exp := e.pack("pack-tok-1")
	exp.ExpiresAt = time.Now().Add(-time.Minute).UnixMilli()
	if _, _, err := e.a.EnrollWithPack(context.Background(), exp, "-", opts); CodeOf(err) != ExitToken {
		t.Fatalf("expired: want 10, got %v", err)
	}

	p := e.pack("pack-tok-1")
	p.Hosts = map[string]string{"mqtt.p03.local": "10.30.1.10", "harbor.p03.local": "10.30.1.12"}
	os.MkdirAll(filepath.Dir(e.a.P.HostsFile()), 0o755)
	os.WriteFile(e.a.P.HostsFile(), []byte("127.0.0.1 localhost\n"), 0o644)
	f := filepath.Join(t.TempDir(), "pack.json")
	pb, _ := json.Marshal(p)
	os.WriteFile(f, pb, 0o600)
	rp, err := ReadPack(f, nil)
	if err != nil {
		t.Fatal(err)
	}
	already, checks, err := e.a.EnrollWithPack(context.Background(), rp, f, opts)
	if err != nil || already {
		t.Fatalf("enroll with pack (token not consumed by the tampered try): %v %v", err, checks)
	}
	if _, err := os.Stat(f); !os.IsNotExist(err) {
		t.Fatal("pack file not deleted")
	}
	hosts, _ := os.ReadFile(e.a.P.HostsFile())
	if !strings.HasPrefix(string(hosts), "127.0.0.1 localhost\n") || !strings.Contains(string(hosts), "10.30.1.10\tmqtt.p03.local") || !strings.Contains(string(hosts), hostsEnd) {
		t.Fatalf("hosts:\n%s", hosts)
	}
	if s := e.state(); s.State != state.Running {
		t.Fatalf("%+v", s)
	}
	for _, c := range checks {
		if c.Name == "tpm" && c.Result != Skip {
			t.Fatalf("tpm in --dev: %+v", c)
		}
	}
	filepath.Walk(e.a.P.Root, func(p string, info os.FileInfo, err error) error {
		if err == nil && info.Mode().IsRegular() {
			if b, _ := os.ReadFile(p); strings.Contains(string(b), "pack-tok-1") {
				t.Errorf("token found in %s", p)
			}
		}
		return nil
	})
	// 다시 실행: 이미 등록 (꾸러미는 쓰지 않는다)
	if already, _, err := e.a.EnrollWithPack(context.Background(), e.pack("other"), "-", opts); !already || err != nil {
		t.Fatalf("re-run: %v %v", already, err)
	}
}

// S2-17: 시각 오차 5분 → preflight 30, 사유 표시. 운영 모드에서 TPM 없으면 FAIL (S2-16).
func TestPreflight(t *testing.T) {
	e := newEnv(t)
	p := e.pack("x")
	checks, err := e.a.Preflight(context.Background(), PreflightOpts{Pack: p, PlainHTTP: true})
	if err != nil {
		t.Fatalf("%v\n%s", err, PreflightText(checks))
	}
	got := map[string]Check{}
	for _, c := range checks {
		got[c.Name] = c
	}
	for _, n := range []string{"tpm", "docker", "compose", "buffer", "trust", "dns", "ra", "clock", "registry", "nic", "inbound"} {
		if _, ok := got[n]; !ok {
			t.Errorf("missing check %s", n)
		}
	}
	if got["tpm"].Result != Skip || got["clock"].Result == Fail || got["registry"].Result != Pass || got["ra"].Result != Pass {
		t.Fatalf("%s", PreflightText(checks))
	}
	e.a.Now = func() time.Time { return time.Now().Add(5 * time.Minute) }
	checks, err = e.a.Preflight(context.Background(), PreflightOpts{Pack: p, PlainHTTP: true})
	if CodeOf(err) != ExitPreflight || !strings.Contains(PreflightText(checks), "FAIL  clock") {
		t.Fatalf("skew: %v\n%s", err, PreflightText(checks))
	}
	e.a.Now = time.Now
	e.a.Dev = false
	checks, err = e.a.Preflight(context.Background(), PreflightOpts{Pack: p})
	if CodeOf(err) != ExitPreflight || !strings.Contains(PreflightText(checks), "FAIL  tpm") {
		t.Fatalf("prod no TPM: %v\n%s", err, PreflightText(checks))
	}
	e.a.Dev = true
	e.d.composeVer = "2.12.0"
	if _, err := e.a.Preflight(context.Background(), PreflightOpts{Pack: p, PlainHTTP: true}); CodeOf(err) != ExitPreflight {
		t.Fatalf("old compose: %v", err)
	}
}

// S2-23: endpoint set 에 잘못된 주소 → 31, 기존 설정 유지. 맞는 주소면 바꾼다.
func TestEndpointSet(t *testing.T) {
	e, _, _ := running(t)
	before, _ := os.ReadFile(e.a.P.AgentYAML())
	if err := e.a.EndpointSet(context.Background(), "127.0.0.1:1", ""); CodeOf(err) != ExitEndpoint {
		t.Fatalf("want 31, got %v", err)
	}
	if err := e.a.EndpointSet(context.Background(), "", "https://127.0.0.1:1"); CodeOf(err) != ExitEndpoint {
		t.Fatalf("want 31, got %v", err)
	}
	after, _ := os.ReadFile(e.a.P.AgentYAML())
	if !bytes.Equal(before, after) {
		t.Fatal("agent.yaml changed")
	}
	if err := e.a.EndpointSet(context.Background(), e.reg.Host(), e.estURL); err != nil {
		t.Fatal(err)
	}
	cfg, _ := config.Load(e.a.P.AgentYAML())
	if cfg.Registry != e.reg.Host() || cfg.RA != e.estURL {
		t.Fatalf("%+v", cfg)
	}
}

// S2-22: 원격 SSH 세션에서 local cmd-switch on → 32.
func TestCmdSwitch(t *testing.T) {
	e := newEnv(t)
	ssh := func(k string) string {
		if k == "SSH_CONNECTION" {
			return "10.0.0.1 5000 10.0.0.2 22"
		}
		return ""
	}
	if err := e.a.SetCmdSwitch(true, ssh); CodeOf(err) != ExitRemote {
		t.Fatalf("want 32, got %v", err)
	}
	if e.a.CmdSwitch() != "disabled" {
		t.Fatal("switch changed")
	}
	if err := e.a.SetCmdSwitch(true, func(string) string { return "" }); err != nil || e.a.CmdSwitch() != "enabled" {
		t.Fatalf("%v %s", err, e.a.CmdSwitch())
	}
}

// S2-21: unenroll 확인 문구 불일치 → 33. --purge → 인증서·키·저널·릴리스 삭제, 컨테이너 0.
func TestUnenroll(t *testing.T) {
	e, _, _ := running(t)
	os.MkdirAll(e.a.P.BufferDir(), 0o755)
	os.WriteFile(filepath.Join(e.a.P.BufferDir(), "journal.db"), []byte("x"), 0o644)
	if err := e.a.Unenroll(context.Background(), true, "WELD-EDGE-099"); CodeOf(err) != ExitConfirm {
		t.Fatalf("want 33, got %v", err)
	}
	if _, err := os.Stat(e.a.P.EdgeCrt()); err != nil {
		t.Fatal("deleted on mismatch")
	}
	if err := e.a.Unenroll(context.Background(), true, edge); err != nil {
		t.Fatal(err)
	}
	for _, p := range []string{e.a.P.EdgeCrt(), e.a.P.EdgeKey(), e.a.P.AgentYAML(), e.a.P.StateFile(), e.a.P.ReleasesDir(), filepath.Join(e.a.P.BufferDir(), "journal.db")} {
		if _, err := os.Stat(p); !os.IsNotExist(err) {
			t.Errorf("%s still exists", p)
		}
	}
	if len(e.d.cs) != 0 {
		t.Fatalf("containers: %+v", e.d.cs)
	}
	if _, err := os.Stat(e.a.P.CosignPub()); err != nil {
		t.Fatal("trust anchor removed")
	}
	st, _ := e.a.Status(context.Background())
	if st.State != state.Unenrolled {
		t.Fatalf("%s", st.State)
	}
}

// reenroll --pack: 같은 ID 로 새 키·새 인증서. 다른 ID 는 11, 409(옛 인증서 미폐기) 는 12 이고 기존 키·인증서를 지킨다.
func TestReenroll(t *testing.T) {
	e, _, _ := running(t)
	old, _ := e.a.LoadCert()
	k0, _ := os.ReadFile(e.a.P.EdgeKey())
	e.est.AddToken("re-1", edge, 0, 0)
	if err := e.a.Reenroll(context.Background(), e.pack("re-1")); CodeOf(err) != ExitPKI || !strings.Contains(err.Error(), "409") {
		t.Fatalf("want 12 (409), got %v", err)
	}
	if k, _ := os.ReadFile(e.a.P.EdgeKey()); !bytes.Equal(k, k0) {
		t.Fatal("key not restored")
	}
	other := e.pack("re-1")
	other.EdgeNodeID = "WELD-EDGE-099"
	if err := e.a.Reenroll(context.Background(), other); CodeOf(err) != ExitIDMismatch {
		t.Fatalf("want 11, got %v", err)
	}
	e.est.Reset(edge) // 사이트의 edge reissue
	if err := e.a.Reenroll(context.Background(), e.pack("re-1")); err != nil {
		t.Fatal(err)
	}
	cur, _ := e.a.LoadCert()
	k1, _ := os.ReadFile(e.a.P.EdgeKey())
	if cur.SerialNumber.Cmp(old.SerialNumber) == 0 || bytes.Equal(k0, k1) {
		t.Fatal("not reissued")
	}
	if _, err := os.Stat(e.a.P.ReleaseDir(e.state().DeployRev)); err != nil {
		t.Fatal("releases must be kept")
	}
}

package agent

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/myiot/iiot-agent/internal/render"
	"github.com/myiot/iiot-agent/internal/state"
)

// 점검 보고서 AUDIT-2026-12-31 의 스펙 02 항목 시험 (A-02 = S3-41, B-02, B-04, B-05, 원격 세션 판별).

func readTrim(t *testing.T, p string) string {
	t.Helper()
	b, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	return strings.TrimSpace(string(b))
}

// S3-41 (C15 쪽): 기본 계정 c03·c04·c05 와 드라이버 계정 비밀번호를 엣지마다 무작위로 만들어 보관(0600)하고
// 매 적용 때 render/localbus/credentials (0644) 로 쓴다. 고정 계정 c01 은 없다. 번들에 credentials 가 없어도 된다.
func TestLocalbusCredentialsPerEdge(t *testing.T) {
	e, _ := runningDrivers(t)
	store := e.a.P.LocalbusSecretsDir()
	rd := filepath.Join(e.a.P.Current(), "render", "localbus", "credentials")
	if fi, err := os.Stat(store); err != nil || fi.Mode().Perm() != 0o700 {
		t.Fatalf("store dir: %v %v", fi, err)
	}
	seen := map[string]string{}
	for _, acct := range []string{"c03", "c04", "c05", "c01-opcua"} {
		fi, err := os.Stat(filepath.Join(store, acct))
		if err != nil || fi.Mode().Perm() != 0o600 {
			t.Fatalf("store %s: %v %v", acct, fi, err)
		}
		ri, err := os.Stat(filepath.Join(rd, acct))
		if err != nil || ri.Mode().Perm() != 0o644 {
			t.Fatalf("render %s: %v %v", acct, ri, err)
		}
		pw := readTrim(t, filepath.Join(store, acct))
		if len(pw) != 48 || pw != readTrim(t, filepath.Join(rd, acct)) {
			t.Fatalf("%s: store and render differ or weak (%d)", acct, len(pw))
		}
		for other, v := range seen {
			if v == pw {
				t.Fatalf("%s and %s share a password", acct, other)
			}
		}
		seen[acct] = pw
	}
	if _, err := os.Stat(filepath.Join(rd, "c01")); !os.IsNotExist(err) {
		t.Fatal("fixed account c01 rendered")
	}
	// 번들에 계정 파일이 없다 (3.1.0 형식)
	if _, err := os.Stat(filepath.Join(e.a.P.Current(), "config", "localbus")); !os.IsNotExist(err) {
		t.Fatal("test bundle carries config/localbus")
	}

	// 다른 엣지(다른 루트)는 다른 값
	e2, _ := runningDrivers(t)
	if readTrim(t, filepath.Join(e2.a.P.LocalbusSecretsDir(), "c03")) == seen["c03"] {
		t.Fatal("two edges share the c03 password")
	}

	// 번들이 바뀌어도(새 릴리스 디렉터리) 같은 값을 다시 렌더링한다
	old := e.state().DeployRev
	e.pushBundle2("3.0.1", driverTmpl, "")
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if e.state().DeployRev == old {
		t.Fatal("bundle did not change")
	}
	rd = filepath.Join(e.a.P.Current(), "render", "localbus", "credentials")
	for acct, pw := range seen {
		if readTrim(t, filepath.Join(rd, acct)) != pw {
			t.Fatalf("%s changed across bundle update", acct)
		}
	}
}

// 보관소를 잃으면 기본 계정 비밀번호가 다시 만들어진다. 파일 하나를 붙인 서비스는 옛 값을 보고 있으므로 재시작 대상이다.
func TestLocalbusRotatedRestartsService(t *testing.T) {
	rr := renderResult{Localbus: render.LocalbusResult{Changed: true, Rotated: []string{"c03", "c05"}}}
	got := restartTargets(rr)
	if !got["uplink"] || !got["health"] || got["cmd"] || len(got) != 2 {
		t.Fatalf("%v", got)
	}
}

// B-02: 로컬 버스 SIGHUP 확인도, 대체 재시작도 실패하면 apply 의 fail() 경로를 탄다: 실패 기록, 직전 조합으로 롤백, 종료 21.
func TestLocalbusReloadFailureRollsBack(t *testing.T) {
	old := LocalbusVerifyWait
	LocalbusVerifyWait = 30 * time.Millisecond
	defer func() { LocalbusVerifyWait = old }()
	e, _ := runningDrivers(t)
	before := e.state().Pair
	e.d.execCode = 5
	e.d.restartErr = errors.New("cannot restart container")
	e.pushDriver("xgt", driverYAML("xgt", "1.0.0", ""), e.driverKey)
	cfgDigest := e.pushConfig(edgeConfigDrivers("{name: opcua}, {name: xgt}", devPLC03+devPLC07), true)
	ups := len(e.d.ups)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitApply || !strings.Contains(err.Error(), "localbus reload") {
		t.Fatalf("want 21 with localbus reload cause, got %v", err)
	}
	st := e.state()
	if st.State != state.RolledBack || st.Pair != before {
		t.Fatalf("state=%s pair=%+v", st.State, st.Pair)
	}
	if st.LastApply == nil || st.LastApply.Result != "rolled_back" || !strings.Contains(st.LastApply.Message, "localbus reload") {
		t.Fatalf("lastApply=%+v", st.LastApply)
	}
	if st.Pending != nil {
		t.Fatal("pending left")
	}
	cand := before
	cand.ConfigRev = cfgDigest
	failed := false
	for _, k := range st.Failed {
		if strings.Contains(k, cfgDigest) {
			failed = true
		}
	}
	if !failed {
		t.Fatalf("failed pair not recorded: %v", st.Failed)
	}
	// 새 조합으로는 compose up 을 하지 않았다 (롤백의 up 1회만)
	if len(e.d.ups)-ups != 1 {
		t.Fatalf("ups=%d", len(e.d.ups)-ups)
	}
	// 직전 조합으로 렌더링이 돌아갔다: xgt 계정 파일 없음
	if _, err := os.Stat(filepath.Join(e.a.P.Current(), "render", "localbus", "credentials", "c01-xgt")); !os.IsNotExist(err) {
		t.Fatal("c01-xgt credential left after rollback")
	}
	// 같은 조합은 다시 시도하지 않는다
	e.d.restartErr, e.d.execCode = nil, 0
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "not retried") {
		t.Fatalf("second: %v", err)
	}
}

// B-04: unenroll --purge 는 명령 링크·드라이버 팩, C04 상태, 로컬 버스 계정 보관소, 프로젝트 볼륨을 지우고 명령 스위치를 끈다.
func TestUnenrollPurgeRemovesEverything(t *testing.T) {
	e, _ := runningDrivers(t)
	p := e.a.P
	for _, d := range []string{filepath.Join(p.CmdLinksDir(), "opcua", "abc"), p.CmdStateDir()} {
		os.MkdirAll(d, 0o755)
		os.WriteFile(filepath.Join(d, "x"), []byte("x"), 0o644)
	}
	if err := e.a.SetCmdSwitch(true, func(string) string { return "" }); err != nil || e.a.CmdSwitch() != "enabled" {
		t.Fatal(err)
	}
	for _, d := range []string{p.DriversDir(), p.LocalbusSecretsDir()} {
		if _, err := os.Stat(d); err != nil {
			t.Fatalf("precondition %s: %v", d, err)
		}
	}
	if err := e.a.Unenroll(context.Background(), true, edge); err != nil {
		t.Fatal(err)
	}
	for _, d := range []string{p.CmdLinksDir(), p.DriversDir(), p.CmdStateDir(), p.LocalbusSecretsDir(), p.ReleasesDir(), p.EdgeConfigsDir()} {
		if _, err := os.Stat(d); !os.IsNotExist(err) {
			t.Errorf("%s still exists", d)
		}
	}
	if b, err := os.ReadFile(p.CmdSwitch()); err != nil || strings.TrimSpace(string(b)) != "disabled" {
		t.Fatalf("cmd-switch: %q %v", b, err)
	}
	rm := strings.Join(e.d.raws, "\n")
	if !strings.Contains(rm, "volume rm -f iiot-edge_cmd-data") || !strings.Contains(rm, "volume rm -f iiot-edge_localbus-data") || strings.Contains(rm, "other_vol") {
		t.Fatalf("volume removal: %s", rm)
	}
}

// purge 가 아니면 팩·보관소·스위치를 남긴다.
func TestUnenrollWithoutPurgeKeepsSwitch(t *testing.T) {
	e, _ := runningDrivers(t)
	e.a.SetCmdSwitch(true, func(string) string { return "" })
	if err := e.a.Unenroll(context.Background(), false, edge); err != nil {
		t.Fatal(err)
	}
	if e.a.CmdSwitch() != "enabled" {
		t.Fatal("switch reset without --purge")
	}
	if _, err := os.Stat(e.a.P.LocalbusSecretsDir()); err != nil {
		t.Fatal("credential store removed without --purge")
	}
	for _, r := range e.d.raws {
		if strings.HasPrefix(r, "volume rm") {
			t.Fatal("volumes removed without --purge")
		}
	}
}

// B-05: journal.commitMs → .env 의 IIOT_JOURNAL_COMMIT_MS (기본 1000).
func TestEnvJournalCommitMs(t *testing.T) {
	e, _, _ := running(t)
	env, _ := os.ReadFile(filepath.Join(e.a.P.Current(), "render", ".env"))
	if !strings.Contains(string(env), "IIOT_JOURNAL_COMMIT_MS=1000\n") {
		t.Fatalf("%s", env)
	}
}

func fakeProc(t *testing.T, dir string, pid, ppid int, comm string) {
	t.Helper()
	d := filepath.Join(dir, strconv.Itoa(pid))
	os.MkdirAll(d, 0o755)
	os.WriteFile(filepath.Join(d, "stat"), []byte(strconv.Itoa(pid)+" ("+comm+") S "+strconv.Itoa(ppid)+" 1 1 0 -1 4194560\n"), 0o644)
}

// 원격 세션 판별: SSH_* 가 없어도(sudo env_reset) 부모 사슬의 sshd, logind 세션 REMOTE=1 로 잡는다.
func TestRemoteSessionSignals(t *testing.T) {
	none := func(string) string { return "" }
	proc, run := t.TempDir(), t.TempDir()
	// 콘솔: login → bash → sudo → iiot-agent
	fakeProc(t, proc, 100, 90, "iiot-agent")
	fakeProc(t, proc, 90, 80, "sudo")
	fakeProc(t, proc, 80, 70, "bash")
	fakeProc(t, proc, 70, 1, "login")
	p := RemoteProbe{Getenv: none, ProcDir: proc, RunDir: run, Pid: 100}
	if why := RemoteSession(p); why != "" {
		t.Fatalf("console session reported remote: %s", why)
	}
	// 환경변수
	if RemoteSession(RemoteProbe{Getenv: func(k string) string {
		if k == "SSH_TTY" {
			return "/dev/pts/0"
		}
		return ""
	}, ProcDir: proc, RunDir: run, Pid: 100}) == "" {
		t.Fatal("SSH_TTY not detected")
	}
	// sshd → bash → sudo → iiot-agent (comm 에 공백·괄호가 있어도 읽는다)
	fakeProc(t, proc, 70, 60, "sshd-session")
	fakeProc(t, proc, 60, 1, "sshd")
	fakeProc(t, proc, 80, 70, "ba sh) x")
	if why := RemoteSession(p); !strings.Contains(why, "sshd-session") {
		t.Fatalf("sshd ancestor not detected: %q", why)
	}
	// 자기 이름이 sshd 로 시작해도 자기 자신은 세지 않는다
	solo := t.TempDir()
	fakeProc(t, solo, 100, 1, "sshd")
	if why := RemoteSession(RemoteProbe{Getenv: none, ProcDir: solo, RunDir: run, Pid: 100}); why != "" {
		t.Fatalf("self counted: %s", why)
	}
	// tmux: 부모 사슬은 끊겼지만 logind 세션이 원격이다 (cgroup 의 session-7.scope)
	tm := t.TempDir()
	fakeProc(t, tm, 100, 90, "iiot-agent")
	fakeProc(t, tm, 90, 1, "tmux: server")
	os.WriteFile(filepath.Join(tm, "100", "cgroup"), []byte("0::/user.slice/user-1000.slice/session-7.scope\n"), 0o644)
	os.WriteFile(filepath.Join(tm, "100", "sessionid"), []byte("4294967295\n"), 0o644)
	os.MkdirAll(filepath.Join(run, "systemd", "sessions"), 0o755)
	os.WriteFile(filepath.Join(run, "systemd", "sessions", "7"), []byte("UID=1000\nREMOTE=1\nREMOTE_HOST=10.0.0.9\n"), 0o644)
	os.WriteFile(filepath.Join(run, "systemd", "sessions", "8"), []byte("UID=1000\nREMOTE=0\nTTY=tty1\n"), 0o644)
	tp := RemoteProbe{Getenv: none, ProcDir: tm, RunDir: run, Pid: 100}
	if why := RemoteSession(tp); !strings.Contains(why, "logind") {
		t.Fatalf("logind remote session not detected: %q", why)
	}
	// audit 세션 ID 로도 찾는다. 로컬 세션(REMOTE=0)은 통과
	os.WriteFile(filepath.Join(tm, "100", "cgroup"), []byte("0::/system.slice/foo.service\n"), 0o644)
	os.WriteFile(filepath.Join(tm, "100", "sessionid"), []byte("7\n"), 0o644)
	if RemoteSession(tp) == "" {
		t.Fatal("audit session id not used")
	}
	os.WriteFile(filepath.Join(tm, "100", "sessionid"), []byte("8\n"), 0o644)
	if why := RemoteSession(tp); why != "" {
		t.Fatalf("local logind session reported remote: %s", why)
	}

	// SetCmdSwitch: sudo 로 SSH_* 가 지워진 원격 세션 → 32, 스위치 그대로
	e := newEnv(t)
	e.a.RemoteProbe = RemoteProbe{ProcDir: proc, RunDir: run, Pid: 100}
	if err := e.a.SetCmdSwitch(true, none); CodeOf(err) != ExitRemote || e.a.CmdSwitch() != "disabled" {
		t.Fatalf("want 32, got %v (%s)", err, e.a.CmdSwitch())
	}
}

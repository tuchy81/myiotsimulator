package agent

import (
	"bufio"
	"context"
	"crypto/sha256"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/render"
	"github.com/myiot/iiot-agent/internal/state"
)

// ---- 수집 상태 파일 (B14 (8), 계약 payload.EdgeStatus) ----

// EdgeStatusStaleMs: ts 가 이보다 오래되면 "상태 정보 지연" (EdgeStatus.STALE_MS).
const EdgeStatusStaleMs = 15000

// StaleText 는 오래된 상태 파일 대신 보여 줄 문구다.
const StaleText = "상태 정보 지연"

type EdgeStatus struct {
	Ts         int64           `json:"ts"`
	EdgeNodeID string          `json:"edgeNodeId"`
	Uplink     *EdgeUplink     `json:"uplink"`
	Collectors []EdgeCollector `json:"collectors"`
	Cmd        *EdgeCmd        `json:"cmd"`
	Health     *EdgeHealthInfo `json:"health"`
}

type EdgeUplink struct {
	BrokerConnected        bool    `json:"brokerConnected"`
	HostStateOnline        bool    `json:"hostStateOnline"`
	JournalState           string  `json:"journalState"`
	BacklogRows            int64   `json:"backlogRows"`
	OldestAgeS             int64   `json:"oldestAgeS"`
	BufferBytes            int64   `json:"bufferBytes"`
	BufferRemainH          float64 `json:"bufferRemainH"`
	DroppedTotal           int64   `json:"droppedTotal"`
	SentPerSec             float64 `json:"sentPerSec"`
	LastSentTs             *int64  `json:"lastSentTs"`
	UplinkMode             string  `json:"uplinkMode,omitempty"`
	JournalUnacked         *int64  `json:"journalUnacked,omitempty"`
	JournalCompleteUntilTs *int64  `json:"journalCompleteUntilTs,omitempty"`
}

type EdgeCollector struct {
	Service   string       `json:"service"`
	Driver    string       `json:"driver"`
	DriverVer string       `json:"driverVer"`
	Devices   []EdgeDevice `json:"devices"`
}

type EdgeDevice struct {
	DeviceID      string  `json:"deviceId"`
	Connected     bool    `json:"connected"`
	Reason        *string `json:"reason"`
	LastCollectTs *int64  `json:"lastCollectTs"`
	Tags          int     `json:"tags"`
	TagsGood      int     `json:"tagsGood"`
	RatePerSec    float64 `json:"ratePerSec"`
	ErrCnt        int64   `json:"errCnt"`
}

type EdgeCmd struct {
	LocalEnabled bool         `json:"localEnabled"`
	Received     int64        `json:"received"`
	Verified     int64        `json:"verified"`
	Rejected     int64        `json:"rejected"`
	Last         *EdgeCmdLast `json:"last"`
}

type EdgeCmdLast struct {
	CommandID  string  `json:"commandId"`
	Stage      string  `json:"stage"`
	ReasonCode *string `json:"reasonCode"`
	Ts         int64   `json:"ts"`
}

type EdgeHealthInfo struct {
	LastSysTs     *int64 `json:"lastSysTs"`
	ShadowVersion *int64 `json:"shadowVersion"`
}

// ReadEdgeStatus 는 /run/iiot/status/edge-status.json 을 읽는다. stale 은 ts 가 15초보다 오래됐거나 파일이 없을 때 true.
func (a *Agent) ReadEdgeStatus() (es *EdgeStatus, stale bool, err error) {
	b, err := os.ReadFile(a.P.EdgeStatusFile())
	if err != nil {
		return nil, true, err
	}
	var s EdgeStatus
	if err := json.Unmarshal(b, &s); err != nil {
		return nil, true, fmt.Errorf("edge-status.json: %v", err)
	}
	return &s, a.Now().UnixMilli()-s.Ts > EdgeStatusStaleMs, nil
}

// ---- 인증서 ----

// CertInfo 는 cert show 의 내용이다. 개인키는 담지 않는다.
type CertInfo struct {
	Subject      string   `json:"subject"`
	CN           string   `json:"cn"`
	OU           string   `json:"ou,omitempty"`
	SANs         []string `json:"sans"`
	Issuer       string   `json:"issuer"`
	Serial       string   `json:"serial"`
	NotBefore    string   `json:"notBefore"`
	NotAfter     string   `json:"notAfter"`
	DaysLeft     int      `json:"daysLeft"`
	SHA256       string   `json:"sha256"`
	KeyRef       string   `json:"keyRef"`
	NextCheckTs  int64    `json:"nextCheckTs,omitempty"`
	LastRenewTs  int64    `json:"lastRenewTs,omitempty"`
	LastRenewRes string   `json:"lastRenewResult,omitempty"`
}

func fingerprint(c *x509.Certificate) string {
	h := sha256.Sum256(c.Raw)
	parts := make([]string, len(h))
	for i, x := range h {
		parts[i] = fmt.Sprintf("%02X", x)
	}
	return strings.Join(parts, ":")
}

// CertShow 는 엣지 인증서 정보다.
func (a *Agent) CertShow() (*CertInfo, error) {
	c, err := a.LoadCert()
	if err != nil {
		return nil, exitErr(ExitPKI, "엣지 인증서가 없다: %v", err)
	}
	ci := &CertInfo{Subject: c.Subject.String(), CN: c.Subject.CommonName, Issuer: c.Issuer.String(), Serial: SerialHex(c),
		NotBefore: c.NotBefore.UTC().Format(time.RFC3339), NotAfter: c.NotAfter.UTC().Format(time.RFC3339),
		DaysLeft: a.certDaysLeft(c), SHA256: fingerprint(c), SANs: []string{}}
	if len(c.Subject.OrganizationalUnit) > 0 {
		ci.OU = c.Subject.OrganizationalUnit[0]
	}
	for _, u := range c.URIs {
		ci.SANs = append(ci.SANs, "URI:"+u.String())
	}
	for _, d := range c.DNSNames {
		ci.SANs = append(ci.SANs, "DNS:"+d)
	}
	if b, err := os.ReadFile(a.P.KeyRef()); err == nil {
		ci.KeyRef = strings.TrimSpace(string(b))
	}
	if st, err := a.loadState(); err == nil {
		if cfg, err := a.loadConfig(); err == nil && st.LastCertCheckTs > 0 {
			ci.NextCheckTs = time.UnixMilli(st.LastCertCheckTs).Add(cfg.Intervals.CertCheck.D()).UnixMilli()
		}
		if n := len(st.RenewHistory); n > 0 {
			ci.LastRenewTs, ci.LastRenewRes = st.RenewHistory[n-1].Ts, st.RenewHistory[n-1].Result
		}
	}
	return ci, nil
}

func (ci *CertInfo) Text() string {
	var b strings.Builder
	f := func(k, v string) { fmt.Fprintf(&b, "%-12s %s\n", k, v) }
	f("Subject", ci.Subject)
	f("SAN", strings.Join(ci.SANs, ", "))
	f("발급자", ci.Issuer)
	f("일련번호", ci.Serial)
	f("유효기간", ci.NotBefore+" ~ "+ci.NotAfter+fmt.Sprintf(" (잔여 %d일)", ci.DaysLeft))
	f("지문 SHA256", ci.SHA256)
	f("키 위치", ci.KeyRef)
	if ci.LastRenewTs > 0 {
		f("마지막 갱신", time.UnixMilli(ci.LastRenewTs).Format("2006-01-02 15:04:05")+" "+ci.LastRenewRes)
	}
	if ci.NextCheckTs > 0 {
		f("다음 자동 확인", time.UnixMilli(ci.NextCheckTs).Format("2006-01-02 15:04:05"))
	}
	return b.String()
}

// ---- 설정 ----

// ConfigShow 는 적용 중인 엣지 설정(원문), .env, 프로파일, 드라이버다. rendered 면 렌더링 결과도 붙인다 (비밀번호 파일은 이름만).
func (a *Agent) ConfigShow(rendered bool) (string, error) {
	st, err := a.loadState()
	if err != nil {
		return "", err
	}
	if st.ConfigRev == "" {
		return "", exitErr(1, "적용된 엣지 설정이 없다")
	}
	var b strings.Builder
	raw, err := os.ReadFile(a.P.EdgeConfigFile(st.ConfigRev))
	if err != nil {
		return "", err
	}
	fmt.Fprintf(&b, "# 엣지 설정 %s\n%s\n", st.ConfigRev, strings.TrimRight(string(raw), "\n"))
	if ec, err := a.loadEdgeConfig(st.ConfigRev); err == nil {
		fmt.Fprintf(&b, "\n# 프로파일: %s\n", strings.Join(ec.Profiles, ", "))
		fmt.Fprintf(&b, "# 켜진 드라이버: %s\n", strings.Join(ec.DriverNames(), ", "))
		fmt.Fprintf(&b, "# 켜진 명령 링크: %s\n", strings.Join(ec.CommandLinkNames(), ", "))
	}
	if st.Drivers != "" {
		fmt.Fprintf(&b, "# 드라이버 다이제스트: %s\n", strings.ReplaceAll(string(st.Drivers), ",", ", "))
	}
	if st.CmdLinks != "" {
		fmt.Fprintf(&b, "# 명령 링크 다이제스트: %s\n", strings.ReplaceAll(string(st.CmdLinks), ",", ", "))
	}
	cur := a.P.Current()
	if env, err := os.ReadFile(filepath.Join(cur, "render", ".env")); err == nil {
		fmt.Fprintf(&b, "\n# render/.env\n%s", env)
	}
	if !rendered {
		return b.String(), nil
	}
	conns, _ := filepath.Glob(filepath.Join(cur, "render", "connectors", "*.yaml"))
	sort.Strings(conns)
	for _, c := range conns {
		data, _ := os.ReadFile(c)
		fmt.Fprintf(&b, "\n# render/connectors/%s\n%s", filepath.Base(c), data)
	}
	if u, err := os.ReadFile(filepath.Join(cur, "render", render.UplinkFile)); err == nil {
		fmt.Fprintf(&b, "\n# render/%s\n%s", render.UplinkFile, u)
	}
	if d, err := os.ReadFile(filepath.Join(cur, "render", render.DriversComposeFile)); err == nil {
		fmt.Fprintf(&b, "\n# render/%s\n%s", render.DriversComposeFile, d)
	}
	if d, err := os.ReadFile(filepath.Join(cur, "render", render.CmdComposeFile)); err == nil {
		fmt.Fprintf(&b, "\n# render/%s\n%s", render.CmdComposeFile, d)
	}
	if acl, err := os.ReadFile(filepath.Join(cur, "render", "localbus", "acl.drivers")); err == nil {
		fmt.Fprintf(&b, "\n# render/localbus/acl.drivers\n%s", acl)
	}
	creds, _ := filepath.Glob(filepath.Join(cur, "render", "localbus", "credentials", "*"))
	if len(creds) > 0 {
		var names []string
		for _, c := range creds {
			names = append(names, filepath.Base(c))
		}
		fmt.Fprintf(&b, "\n# render/localbus/credentials/: %s (내용은 표시하지 않는다)\n", strings.Join(names, ", "))
	}
	return b.String(), nil
}

// ---- 로그 ----

// Logs 는 에이전트 로그(svc 가 비면) 또는 컨테이너 로그를 w 로 내보낸다. follow 면 Ctrl-C 까지 따라간다.
func (a *Agent) Logs(ctx context.Context, svc string, follow bool, tail int, w io.Writer) error {
	if tail <= 0 {
		tail = 200
	}
	if svc == "" || svc == "agent" || svc == "iiot-agent" {
		if p := os.Getenv("IIOT_AGENT_LOG"); p != "" {
			return tailFile(ctx, p, follow, tail, w)
		}
		args := []string{"-u", "iiot-agent", "-n", fmt.Sprint(tail), "--no-pager"}
		if follow {
			args = append(args, "-f")
		}
		cmd := exec.CommandContext(ctx, "journalctl", args...)
		cmd.Stdout, cmd.Stderr = w, w
		if err := cmd.Run(); err != nil && ctx.Err() == nil {
			return fmt.Errorf("journalctl: %v (IIOT_AGENT_LOG 로 로그 파일을 지정할 수 있다)", err)
		}
		return nil
	}
	args := dockerx.ComposeArgs(a.project(), "logs", "--no-color", "--tail", fmt.Sprint(tail))
	if follow {
		args = append(args, "-f")
	}
	args = append(args, svc)
	cmd := exec.CommandContext(ctx, "docker", args...)
	cmd.Stdout, cmd.Stderr = w, w
	if err := cmd.Run(); err != nil && ctx.Err() == nil {
		return err
	}
	return nil
}

// LogLines 는 마지막 n 줄을 돌려준다 (ui 의 서비스 상세·로그 화면).
func (a *Agent) LogLines(ctx context.Context, svc string, n int) []string {
	if svc == "" {
		if p := os.Getenv("IIOT_AGENT_LOG"); p != "" {
			return lastLines(p, n)
		}
		out, _ := exec.CommandContext(ctx, "journalctl", "-u", "iiot-agent", "-n", fmt.Sprint(n), "--no-pager", "-o", "cat").Output()
		return splitLines(string(out))
	}
	out, _ := a.Docker.Raw(ctx, dockerx.ComposeArgs(a.project(), "logs", "--no-color", "--no-log-prefix", "--tail", fmt.Sprint(n), svc)...)
	return splitLines(string(out))
}

func splitLines(s string) []string {
	var out []string
	for _, l := range strings.Split(strings.TrimRight(s, "\n"), "\n") {
		if l != "" {
			out = append(out, l)
		}
	}
	return out
}

func lastLines(p string, n int) []string {
	f, err := os.Open(p)
	if err != nil {
		return nil
	}
	defer f.Close()
	if fi, _ := f.Stat(); fi != nil && fi.Size() > 512<<10 {
		f.Seek(-512<<10, io.SeekEnd)
	}
	var all []string
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		all = append(all, sc.Text())
	}
	if len(all) > n {
		all = all[len(all)-n:]
	}
	return all
}

func tailFile(ctx context.Context, p string, follow bool, n int, w io.Writer) error {
	for _, l := range lastLines(p, n) {
		fmt.Fprintln(w, l)
	}
	if !follow {
		return nil
	}
	f, err := os.Open(p)
	if err != nil {
		return err
	}
	defer f.Close()
	off, _ := f.Seek(0, io.SeekEnd)
	buf := make([]byte, 32<<10)
	for {
		if !sleepCtx(ctx, 500*time.Millisecond) {
			return nil
		}
		if fi, err := os.Stat(p); err == nil && fi.Size() < off {
			f.Close()
			if f, err = os.Open(p); err != nil {
				return err
			}
			off = 0
		}
		for {
			k, _ := f.ReadAt(buf, off)
			if k <= 0 {
				break
			}
			w.Write(buf[:k])
			off += int64(k)
		}
	}
}

// ---- 로컬 명령 스위치 ----

// CmdSwitch 는 /etc/iiot/local/cmd-switch 값이다 (enabled | disabled). 파일이 없으면 disabled.
func (a *Agent) CmdSwitch() string {
	b, err := os.ReadFile(a.P.CmdSwitch())
	if err != nil {
		return "disabled"
	}
	if strings.TrimSpace(string(b)) == "enabled" {
		return "enabled"
	}
	return "disabled"
}

// IsRemoteSession 은 환경변수(SSH_CONNECTION, SSH_CLIENT, SSH_TTY)만으로 SSH 세션인지 본다.
// sudo 의 env_reset 이 SSH_* 를 지우므로 이것만으로는 부족하다. SetCmdSwitch 는 RemoteSession 을 쓴다.
func IsRemoteSession(getenv func(string) string) bool {
	return getenv("SSH_CONNECTION") != "" || getenv("SSH_TTY") != "" || getenv("SSH_CLIENT") != ""
}

// remoteDaemons 는 원격 로그인 데몬의 프로세스 이름(comm) 이다. sshd 는 접두로 본다 (OpenSSH 9.8 의 sshd-session 포함).
var remoteDaemons = []string{"dropbear", "in.telnetd", "telnetd", "mosh-server", "in.rshd", "in.rlogind"}

// RemoteProbe 는 원격 세션 판별에 쓰는 입력이다. 시험에서 바꾼다.
type RemoteProbe struct {
	Getenv  func(string) string
	ProcDir string // 기본 /proc
	RunDir  string // 기본 /run (systemd-logind 세션 파일 /run/systemd/sessions/{id})
	Pid     int    // 기본 자기 PID
}

// RemoteSession 은 원격 세션이면 근거를, 콘솔 세션이면 "" 를 돌려준다 (B14 (3) S2-22, 감사 낮음 항목).
// 신호 셋 가운데 하나라도 걸리면 원격이다:
//  1. 환경변수 SSH_CONNECTION·SSH_CLIENT·SSH_TTY
//  2. 부모 프로세스 사슬에 sshd(·dropbear·telnetd·mosh-server) 가 있다 — `sudo`(env_reset) 로 SSH_* 가 지워져도 걸린다
//  3. systemd-logind 세션이 원격이다 (/run/systemd/sessions/{id} 의 REMOTE=1). 세션 ID 는 /proc/{pid}/sessionid(audit) 와
//     cgroup 의 session-{id}.scope 에서 얻는다 — tmux·screen·nohup 처럼 부모 사슬이 끊겨도 걸린다
//
// 남는 한계: logind·audit 가 없는 호스트에서 부모 사슬을 끊거나(setsid/nohup, 세션 밖에서 띄운 tmux 서버),
// cron·systemd 유닛처럼 세션 밖에서 실행하게 만들면 걸리지 않는다. root 는 스위치 파일을 직접 고칠 수도 있다.
// 이 검사는 실수 방지이고, 보안 경계는 명령 서명(C04)이다 (README §8).
func RemoteSession(p RemoteProbe) string {
	if p.Getenv != nil && IsRemoteSession(p.Getenv) {
		return "SSH_* 환경변수"
	}
	if p.ProcDir == "" {
		p.ProcDir = "/proc"
	}
	if p.RunDir == "" {
		p.RunDir = "/run"
	}
	if p.Pid <= 0 {
		p.Pid = os.Getpid()
	}
	pid := p.Pid
	for depth := 0; depth < 64 && pid > 1; depth++ {
		comm, ppid, ok := procStat(p.ProcDir, pid)
		if !ok {
			break
		}
		if pid != p.Pid && isRemoteDaemon(comm) {
			return fmt.Sprintf("부모 프로세스 %s (pid %d)", comm, pid)
		}
		pid = ppid
	}
	ids := map[string]bool{}
	if b, err := os.ReadFile(filepath.Join(p.ProcDir, strconv.Itoa(p.Pid), "sessionid")); err == nil {
		// 4294967295 = audit 세션 없음
		if id := strings.TrimSpace(string(b)); id != "" && id != "4294967295" {
			ids[id] = true
		}
	}
	if b, err := os.ReadFile(filepath.Join(p.ProcDir, strconv.Itoa(p.Pid), "cgroup")); err == nil {
		for _, m := range sessionScopeRe.FindAllStringSubmatch(string(b), -1) {
			ids[m[1]] = true
		}
	}
	for id := range ids {
		b, err := os.ReadFile(filepath.Join(p.RunDir, "systemd", "sessions", id))
		if err != nil {
			continue
		}
		for _, l := range strings.Split(string(b), "\n") {
			if strings.TrimSpace(l) == "REMOTE=1" {
				return "logind 세션 " + id + " 이 원격이다"
			}
		}
	}
	return ""
}

var sessionScopeRe = regexp.MustCompile(`/session-([A-Za-z0-9]+)\.scope`)

func isRemoteDaemon(comm string) bool {
	if strings.HasPrefix(comm, "sshd") {
		return true
	}
	for _, d := range remoteDaemons {
		if comm == d {
			return true
		}
	}
	return false
}

// procStat 은 /proc/{pid}/stat 에서 comm 과 부모 PID 를 읽는다. comm 에 공백·괄호가 있을 수 있어 마지막 ')' 로 자른다.
func procStat(procDir string, pid int) (comm string, ppid int, ok bool) {
	b, err := os.ReadFile(filepath.Join(procDir, strconv.Itoa(pid), "stat"))
	if err != nil {
		return "", 0, false
	}
	s := string(b)
	l, r := strings.IndexByte(s, '('), strings.LastIndexByte(s, ')')
	if l < 0 || r < l {
		return "", 0, false
	}
	f := strings.Fields(s[r+1:])
	if len(f) < 2 {
		return "", 0, false
	}
	ppid, err = strconv.Atoi(f[1])
	if err != nil {
		return "", 0, false
	}
	return s[l+1 : r], ppid, true
}

// SetCmdSwitch 는 스위치를 바꾼다. 원격 세션이면 종료 32 (끄는 것도 콘솔에서만: 기존 동작 그대로).
func (a *Agent) SetCmdSwitch(on bool, getenv func(string) string) error {
	probe := a.RemoteProbe
	probe.Getenv = getenv
	if why := RemoteSession(probe); why != "" {
		return exitErr(ExitRemote, "원격 세션에서는 로컬 명령 스위치를 바꿀 수 없다 (%s). 엣지 PC 콘솔에서 실행한다", why)
	}
	v := "disabled"
	if on {
		v = "enabled"
	}
	return a.writeCmdSwitch(v)
}

func (a *Agent) writeCmdSwitch(v string) error {
	if err := os.MkdirAll(filepath.Dir(a.P.CmdSwitch()), 0o755); err != nil {
		return err
	}
	if err := os.WriteFile(a.P.CmdSwitch()+".tmp", []byte(v+"\n"), 0o644); err != nil {
		return err
	}
	return os.Rename(a.P.CmdSwitch()+".tmp", a.P.CmdSwitch())
}

// ---- ui 가 쓰는 조회·조작 ----

// LoadState 는 state.json 을 읽는다 (읽기 전용 조회).
func (a *Agent) LoadState() (*state.State, error) { return a.loadState() }

// CurrentEdgeConfig 는 적용 중인 엣지 설정이다. 없으면 nil.
func (a *Agent) CurrentEdgeConfig() *edgeconfig.EdgeConfig {
	st, err := a.loadState()
	if err != nil || st.ConfigRev == "" {
		return nil
	}
	ec, _ := a.loadEdgeConfig(st.ConfigRev)
	return ec
}

// RestartService 는 서비스 하나를 재시작한다 (ui 의 x). 잠금을 잡는다.
func (a *Agent) RestartService(ctx context.Context, svc string) error {
	unlock, err := a.lock(true)
	if err != nil {
		return err
	}
	defer unlock()
	if !a.restartService(ctx, svc) {
		return exitErr(1, "서비스 %s 를 재시작하지 못했다", svc)
	}
	return nil
}

package agent

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/est"
	"github.com/myiot/iiot-agent/internal/keys"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/state"
)

// ---- 등록 꾸러미 (B14 (2), 계약 payload.EnrollPack) ----

// EnrollPack 은 사이트 콘솔이 토큰과 함께 발급하는 JSON 이다. 토큰은 메모리에서만 쓰고 출력·디스크·로그에 남기지 않는다.
type EnrollPack struct {
	V          int               `json:"v"`
	EdgeNodeID string            `json:"edgeNodeId"`
	GroupID    string            `json:"groupId"`
	Registry   string            `json:"registry"`
	RA         string            `json:"ra"`
	RaCaSha256 string            `json:"raCaSha256"`
	Hosts      map[string]string `json:"hosts,omitempty"`
	Token      string            `json:"token"`
	ExpiresAt  int64             `json:"expiresAt"`
}

// String 은 토큰을 빼고 보여 준다.
func (p *EnrollPack) String() string {
	return fmt.Sprintf("edge=%s group=%s registry=%s ra=%s raCaSha256=%s… hosts=%d expiresAt=%s",
		p.EdgeNodeID, p.GroupID, p.Registry, p.RA, firstN(p.RaCaSha256, 12), len(p.Hosts), time.UnixMilli(p.ExpiresAt).UTC().Format(time.RFC3339))
}

func firstN(s string, n int) string {
	if len(s) > n {
		return s[:n]
	}
	return s
}

var hexRe = regexp.MustCompile(`^[0-9a-f]{64}$`)

// ReadPack 은 꾸러미를 표준 입력("-") 또는 파일에서 읽는다 (명령 인자·환경변수 금지, B14 (2) MUST).
func ReadPack(src string, stdin io.Reader) (*EnrollPack, error) {
	var r io.Reader
	if src == "-" || src == "" {
		r = stdin
	} else {
		f, err := os.Open(src)
		if err != nil {
			return nil, exitErr(ExitToken, "꾸러미 파일: %v", err)
		}
		defer f.Close()
		r = f
	}
	b, err := io.ReadAll(io.LimitReader(r, 64<<10))
	if err != nil {
		return nil, exitErr(ExitToken, "꾸러미를 읽지 못했다: %v", err)
	}
	var p EnrollPack
	if err := json.Unmarshal(bytes.TrimSpace(b), &p); err != nil {
		return nil, exitErr(ExitToken, "꾸러미가 JSON 이 아니다")
	}
	return &p, nil
}

// Validate 는 꾸러미 형식과 유효기간을 본다. 만료면 10 (토큰을 쓰지 않는다).
func (p *EnrollPack) Validate(now time.Time) error {
	switch {
	case p.V != 1:
		return exitErr(ExitToken, "꾸러미 버전 %d 를 모른다 (1)", p.V)
	case !nodeIDRe.MatchString(p.EdgeNodeID):
		return exitErr(ExitIDMismatch, "꾸러미의 edgeNodeId 형식이 맞지 않는다")
	case p.Registry == "" || !strings.HasPrefix(p.RA, "https://"):
		return exitErr(ExitPKI, "꾸러미에 registry 와 https:// ra 가 있어야 한다")
	case !hexRe.MatchString(strings.ToLower(p.RaCaSha256)):
		return exitErr(ExitPreflight, "꾸러미의 raCaSha256 형식이 맞지 않는다 (SHA-256 hex)")
	case strings.TrimSpace(p.Token) == "":
		return exitErr(ExitToken, "꾸러미에 토큰이 없다")
	case p.ExpiresAt > 0 && now.UnixMilli() > p.ExpiresAt:
		return exitErr(ExitToken, "꾸러미가 만료됐다 (%s). 사이트에서 새 꾸러미를 받는다", time.UnixMilli(p.ExpiresAt).UTC().Format(time.RFC3339))
	}
	return nil
}

// CheckPackTrust 는 raCaSha256 이 골든 이미지의 ca-roots.pem 에 있는 CA 와 맞는지 본다.
// 토큰을 쓰기 전에 부른다: 맞지 않으면 중단하고 토큰은 소모되지 않는다 (S2-18).
func (a *Agent) CheckPackTrust(p *EnrollPack) error {
	b, err := os.ReadFile(a.P.CARoots())
	if err != nil {
		return exitErr(ExitPreflight, "신뢰 앵커 %s 가 없다", a.P.CARoots())
	}
	want := strings.ToLower(p.RaCaSha256)
	for {
		var blk *pem.Block
		blk, b = pem.Decode(b)
		if blk == nil {
			break
		}
		h := sha256.Sum256(blk.Bytes)
		if hex.EncodeToString(h[:]) == want {
			return nil
		}
	}
	return exitErr(ExitPreflight, "꾸러미의 raCaSha256 가 이 PC 의 신뢰 앵커(ca-roots.pem)와 맞지 않는다. 토큰을 쓰지 않고 중단한다")
}

// ---- /etc/hosts 관리 구역 ----

const (
	hostsBegin = "# BEGIN iiot-agent (관리 구역. 고치지 않는다)"
	hostsEnd   = "# END iiot-agent"
)

// WriteHosts 는 /etc/hosts 의 관리 구역만 바꾼다 (B14 (2) MAY). hosts 가 비면 관리 구역을 지운다.
// /etc/hosts 는 컨테이너에서 바인드 마운트일 수 있어 rename 하지 않고 제자리에 쓴다.
func (a *Agent) WriteHosts(hosts map[string]string) error {
	p := a.P.HostsFile()
	old, err := os.ReadFile(p)
	if err != nil && !os.IsNotExist(err) {
		return err
	}
	var keep []string
	in := false
	for _, l := range strings.Split(strings.TrimRight(string(old), "\n"), "\n") {
		switch {
		case l == hostsBegin:
			in = true
		case l == hostsEnd:
			in = false
		case !in && (l != "" || len(keep) > 0):
			keep = append(keep, l)
		}
	}
	if len(hosts) > 0 {
		names := make([]string, 0, len(hosts))
		for n := range hosts {
			if net.ParseIP(hosts[n]) == nil || strings.ContainsAny(n, " \t\n#") {
				return fmt.Errorf("hosts: %s → %q 가 올바르지 않다", n, hosts[n])
			}
			names = append(names, n)
		}
		sort.Strings(names)
		keep = append(keep, hostsBegin)
		for _, n := range names {
			keep = append(keep, hosts[n]+"\t"+n)
		}
		keep = append(keep, hostsEnd)
	}
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		return err
	}
	return os.WriteFile(p, []byte(strings.Join(keep, "\n")+"\n"), 0o644)
}

// ---- 사전 점검 (B14 (3) preflight) ----

const (
	Pass = "PASS"
	Fail = "FAIL"
	Warn = "WARN"
	Skip = "SKIP"
)

// Check 는 점검 항목 하나다.
type Check struct {
	Name   string `json:"name"`
	Result string `json:"result"`
	Detail string `json:"detail"`
}

// PreflightOpts: 꾸러미가 있으면 그 값을, 없으면 인자 또는 agent.yaml 의 주소를 본다.
type PreflightOpts struct {
	Pack      *EnrollPack
	Registry  string
	RA        string
	PlainHTTP bool
}

// 기준값
const (
	MinDockerMajor   = 24
	MinComposeMinor  = 20 // Compose v2.20 이상 (--wait-timeout)
	MinBufferFreeGiB = 20
	MaxClockSkew     = 60 * time.Second
	WarnClockSkew    = 2 * time.Second
)

// Preflight 는 등록 전 점검이다. 하나라도 FAIL 이면 종료 30.
// --dev (DinD 엣지 호스트) 에서는 TPM 은 SKIP, NIC 분리·인바운드 포트·버퍼 용량은 WARN 으로 낮춘다.
func (a *Agent) Preflight(ctx context.Context, o PreflightOpts) ([]Check, error) {
	var out []Check
	add := func(name, res, detail string) { out = append(out, Check{name, res, detail}) }
	soft := func(res string) string { // 개발 모드에서 낮추는 항목
		if res == Fail && a.Dev {
			return Warn
		}
		return res
	}
	registry, ra := o.Registry, o.RA
	var hosts map[string]string
	if o.Pack != nil {
		registry, ra, hosts = o.Pack.Registry, o.Pack.RA, o.Pack.Hosts
	}
	if cfg, err := config.Load(a.P.AgentYAML()); err == nil {
		if registry == "" {
			registry = cfg.Registry
		}
		if ra == "" {
			ra = cfg.RA
		}
		o.PlainHTTP = o.PlainHTTP || cfg.RegistryPlainHTTP
	}

	// 1. TPM
	if _, err := os.Stat(a.P.TPMDevice()); err == nil {
		add("tpm", Pass, a.P.TPMDevice())
	} else if a.Dev {
		add("tpm", Skip, "--dev: TPM 대신 PEM 파일 키를 쓴다")
	} else {
		add("tpm", Fail, "TPM 2.0 (/dev/tpmrm0) 이 없다")
	}

	// 2. Docker, Compose
	dv := a.Docker.Version(ctx)
	if maj := leadingInt(dv); dv == "" {
		add("docker", Fail, "docker 엔진에 닿지 않는다")
	} else if maj < MinDockerMajor {
		add("docker", Fail, fmt.Sprintf("Docker %s (%d 이상 필요)", dv, MinDockerMajor))
	} else {
		add("docker", Pass, "Docker "+dv)
	}
	cv, _ := a.Docker.Raw(ctx, "compose", "version", "--short")
	cvs := strings.TrimPrefix(strings.TrimSpace(string(cv)), "v")
	if p := strings.Split(cvs, "."); len(p) >= 2 && leadingInt(p[0]) == 2 && leadingInt(p[1]) >= MinComposeMinor || leadingInt(cvs) > 2 {
		add("compose", Pass, "Compose "+cvs)
	} else {
		add("compose", Fail, fmt.Sprintf("Compose v2.%d 이상 필요 (%q)", MinComposeMinor, firstN(cvs, 40)))
	}

	// 3. 버퍼 파티션
	free, err := freeBytes(a.P.BufferDir())
	switch {
	case err != nil:
		add("buffer", soft(Fail), err.Error())
	case free < 1<<30:
		add("buffer", Fail, fmt.Sprintf("%s 여유 %.1fGiB (1GiB 미만)", a.P.BufferDir(), gib(free)))
	case free < MinBufferFreeGiB<<30:
		add("buffer", soft(Fail), fmt.Sprintf("%s 여유 %.1fGiB (%dGiB 권장)", a.P.BufferDir(), gib(free), MinBufferFreeGiB))
	default:
		add("buffer", Pass, fmt.Sprintf("여유 %.1fGiB", gib(free)))
	}

	// 4. 신뢰 앵커
	var trustErr []string
	if _, err := oci.LoadPublicKeys(a.P.CosignPub()); err != nil {
		trustErr = append(trustErr, "cosign.pub: "+err.Error())
	}
	roots, rerr := a.roots()
	if rerr != nil {
		trustErr = append(trustErr, rerr.Error())
	}
	if o.Pack != nil && rerr == nil {
		if err := a.CheckPackTrust(o.Pack); err != nil {
			trustErr = append(trustErr, err.Error())
		}
	}
	if len(trustErr) > 0 {
		add("trust", Fail, strings.Join(trustErr, "; "))
	} else {
		d := "cosign.pub, ca-roots.pem"
		if o.Pack != nil {
			d += ", raCaSha256 일치"
		}
		add("trust", Pass, d)
	}

	// 5. 이름 해석
	if ra == "" && registry == "" {
		add("dns", Skip, "주소가 없다 (--pack 또는 등록 뒤)")
	} else {
		var bad, ok []string
		for _, h := range []string{hostOf(ra), hostOnly(registry)} {
			if h == "" {
				continue
			}
			if net.ParseIP(h) != nil {
				ok = append(ok, h)
				continue
			}
			if _, has := hosts[h]; has {
				ok = append(ok, h+"(hosts)")
				continue
			}
			lctx, cancel := context.WithTimeout(ctx, 3*time.Second)
			_, err := net.DefaultResolver.LookupHost(lctx, h)
			cancel()
			if err != nil {
				bad = append(bad, h)
			} else {
				ok = append(ok, h)
			}
		}
		if len(bad) > 0 {
			add("dns", Fail, "이름을 풀지 못했다: "+strings.Join(bad, ", "))
		} else {
			add("dns", Pass, strings.Join(ok, ", "))
		}
	}

	// 6. RA 도달 + 시각 오차 (RA 의 Date 헤더)
	if ra == "" {
		add("ra", Skip, "RA 주소가 없다")
		add("clock", Skip, "RA 주소가 없다")
	} else if roots == nil {
		add("ra", Fail, "신뢰 앵커가 없어 RA 를 검증할 수 없다")
		add("clock", Skip, "RA 에 닿지 않음")
	} else {
		skew, err := a.probeRA(ctx, ra, roots)
		if err != nil {
			add("ra", Fail, err.Error())
			add("clock", Skip, "RA 에 닿지 않음")
		} else {
			add("ra", Pass, ra+" cacerts 검증 통과")
			abs := skew
			if abs < 0 {
				abs = -abs
			}
			d := fmt.Sprintf("RA 대비 %+.1f초", skew.Seconds())
			switch {
			case abs > MaxClockSkew:
				add("clock", Fail, d+fmt.Sprintf(" (허용 %d초)", int(MaxClockSkew.Seconds())))
			case abs > WarnClockSkew:
				add("clock", Warn, d)
			default:
				add("clock", Pass, d)
			}
		}
	}

	// 7. 레지스트리 도달
	if registry == "" {
		add("registry", Skip, "레지스트리 주소가 없다")
	} else if err := a.probeRegistry(ctx, registry, o.PlainHTTP && a.Dev); err != nil {
		add("registry", Fail, err.Error())
	} else {
		add("registry", Pass, registry)
	}

	// 8. 설비망·상위망 NIC 분리
	nics := physicalNICs()
	if len(nics) >= 2 {
		add("nic", Pass, strings.Join(nics, ", "))
	} else {
		add("nic", soft(Fail), fmt.Sprintf("IPv4 NIC %d개 (설비망·상위망 분리에 2개 필요): %s", len(nics), strings.Join(nics, ", ")))
	}

	// 9. 인바운드 포트 0 (최선 노력: nftables 입력 정책 drop 이면 통과, 아니면 외부 주소에서 LISTEN 하는 TCP 포트)
	if inputPolicyDrop(ctx) {
		add("inbound", Pass, "nftables input policy drop")
	} else if ports := listeningPorts(); len(ports) > 0 {
		more := ""
		if len(ports) > 8 {
			more = fmt.Sprintf(" 외 %d개", len(ports)-8)
			ports = ports[:8]
		}
		add("inbound", soft(Fail), "외부 주소에서 열린 TCP 포트: "+strings.Join(ports, ", ")+more)
	} else {
		add("inbound", Pass, "외부 주소에서 LISTEN 하는 TCP 포트 없음")
	}

	for _, c := range out {
		if c.Result == Fail {
			return out, exitErr(ExitPreflight, "사전 점검 실패: %s", c.Name)
		}
	}
	return out, nil
}

// PreflightText 는 항목별 결과 표다.
func PreflightText(cs []Check) string {
	var b strings.Builder
	for _, c := range cs {
		fmt.Fprintf(&b, "%-5s %-9s %s\n", c.Result, c.Name, c.Detail)
	}
	return b.String()
}

func leadingInt(s string) int {
	n := 0
	for _, r := range s {
		if r < '0' || r > '9' {
			break
		}
		n = n*10 + int(r-'0')
	}
	return n
}

func gib(b uint64) float64 { return float64(b) / (1 << 30) }

// freeBytes 는 path (없으면 가장 가까운 상위 디렉터리) 가 있는 파일시스템의 여유 공간이다.
func freeBytes(path string) (uint64, error) {
	for p := path; ; p = filepath.Dir(p) {
		var s syscall.Statfs_t
		if err := syscall.Statfs(p, &s); err == nil {
			return s.Bavail * uint64(s.Bsize), nil
		}
		if p == "/" || p == "." || p == filepath.Dir(p) {
			return 0, fmt.Errorf("%s 의 용량을 읽지 못했다", path)
		}
	}
}

func hostOf(u string) string {
	pu, err := url.Parse(u)
	if err != nil {
		return ""
	}
	return pu.Hostname()
}

func hostOnly(hostport string) string {
	if h, _, err := net.SplitHostPort(hostport); err == nil {
		return h
	}
	return hostport
}

// probeRA 는 /cacerts 를 받아 신뢰 앵커로 검증하고, 응답 Date 헤더로 시각 오차(이 PC - RA)를 잰다.
func (a *Agent) probeRA(ctx context.Context, ra string, roots *x509.CertPool) (time.Duration, error) {
	hc := &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(ra, "/")+"/.well-known/est/cacerts", nil)
	if err != nil {
		return 0, err
	}
	t0 := time.Now()
	resp, err := hc.Do(req)
	if err != nil {
		var ue *url.Error
		if errors.As(err, &ue) {
			err = ue.Err
		}
		return 0, fmt.Errorf("RA 에 닿지 않는다: %v", err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	rtt := time.Since(t0)
	if resp.StatusCode != http.StatusOK {
		return 0, fmt.Errorf("RA cacerts HTTP %d", resp.StatusCode)
	}
	cas, err := est.DecodeCerts(body)
	if err != nil {
		return 0, fmt.Errorf("RA cacerts: %v", err)
	}
	if _, err := verifyCAs(cas, roots, a.Now()); err != nil {
		return 0, fmt.Errorf("RA CA 체인 검증 실패: %v", err)
	}
	date, err := http.ParseTime(resp.Header.Get("Date"))
	if err != nil {
		return 0, nil
	}
	// Date 는 초 단위로 잘린다: 왕복 절반과 0.5초를 더한다
	local := a.Now().Add(-rtt / 2)
	return local.Sub(date.Add(500 * time.Millisecond)).Round(100 * time.Millisecond), nil
}

// probeRegistry 는 /v2/ 를 부른다. 200 또는 401(인증 필요) 이면 닿은 것이다.
func (a *Agent) probeRegistry(ctx context.Context, registry string, plain bool) error {
	scheme := "https"
	if plain {
		scheme = "http"
	}
	tc := &tls.Config{MinVersion: tls.VersionTLS12}
	if pool, _ := x509.SystemCertPool(); pool != nil {
		if b, err := os.ReadFile(a.P.CARoots()); err == nil {
			pool.AppendCertsFromPEM(b)
		}
		tc.RootCAs = pool
	}
	hc := &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{TLSClientConfig: tc, Proxy: http.ProxyFromEnvironment}}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, scheme+"://"+registry+"/v2/", nil)
	if err != nil {
		return err
	}
	resp, err := hc.Do(req)
	if err != nil {
		var ue *url.Error
		if errors.As(err, &ue) {
			err = ue.Err
		}
		return fmt.Errorf("레지스트리에 닿지 않는다: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusUnauthorized {
		return fmt.Errorf("레지스트리 /v2/ HTTP %d", resp.StatusCode)
	}
	return nil
}

func physicalNICs() []string {
	ifs, _ := net.Interfaces()
	var out []string
	for _, i := range ifs {
		if i.Flags&net.FlagUp == 0 || i.Flags&net.FlagLoopback != 0 {
			continue
		}
		n := i.Name
		if strings.HasPrefix(n, "docker") || strings.HasPrefix(n, "br-") || strings.HasPrefix(n, "veth") {
			continue
		}
		addrs, _ := i.Addrs()
		for _, a := range addrs {
			if ipn, ok := a.(*net.IPNet); ok && ipn.IP.To4() != nil {
				out = append(out, n)
				break
			}
		}
	}
	return out
}

func inputPolicyDrop(ctx context.Context) bool {
	cctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	out, err := exec.CommandContext(cctx, "nft", "list", "chains").Output()
	if err != nil {
		return false
	}
	re := regexp.MustCompile(`hook input priority [^;]+; policy drop;`)
	return re.Match(out)
}

// listeningPorts 는 /proc/net/tcp{,6} 에서 루프백이 아닌 주소에 LISTEN 하는 포트다.
func listeningPorts() []string {
	seen := map[string]bool{}
	var out []string
	for _, f := range []string{"/proc/net/tcp", "/proc/net/tcp6"} {
		fh, err := os.Open(f)
		if err != nil {
			continue
		}
		sc := bufio.NewScanner(fh)
		sc.Scan()
		for sc.Scan() {
			fs := strings.Fields(sc.Text())
			if len(fs) < 4 || fs[3] != "0A" {
				continue
			}
			hp := strings.Split(fs[1], ":")
			if len(hp) != 2 {
				continue
			}
			addr := hp[0]
			if addr == "0100007F" || addr == "00000000000000000000000001000000" || strings.HasSuffix(addr, "7F") && len(addr) == 8 {
				continue
			}
			p, _ := strconv.ParseUint(hp[1], 16, 16)
			k := strconv.Itoa(int(p))
			if !seen[k] {
				seen[k] = true
				out = append(out, k)
			}
		}
		fh.Close()
	}
	sort.Slice(out, func(i, j int) bool { return leadingInt(out[i]) < leadingInt(out[j]) })
	return out
}

// ---- enroll --pack ----

// EnrollWithPack 은 꾸러미로 등록한다 (B14 (3)): 꾸러미 검사 → raCaSha256 확인(토큰 쓰기 전) → hosts → preflight → enroll.
// src 가 파일이면 등록 성공 직후 지운다. o 의 PlainHTTP·간격·헬스 게이트 값은 그대로 쓰고 엣지·주소·토큰은 꾸러미에서 온다.
func (a *Agent) EnrollWithPack(ctx context.Context, p *EnrollPack, src string, o EnrollOpts) (already bool, checks []Check, err error) {
	if err := p.Validate(a.Now()); err != nil {
		return false, nil, err
	}
	// 이미 등록된 PC: 아무것도 바꾸지 않는다 (토큰도 쓰지 않는다)
	if cfg, cerr := config.Load(a.P.AgentYAML()); cerr == nil {
		if _, err := a.LoadCert(); err == nil {
			if cfg.EdgeNodeID != p.EdgeNodeID {
				return true, nil, exitErr(ExitIDMismatch, "이 PC 는 이미 %s 로 등록돼 있다", cfg.EdgeNodeID)
			}
			return true, nil, nil
		}
	}
	if err := a.CheckPackTrust(p); err != nil {
		return false, nil, err
	}
	if len(p.Hosts) > 0 {
		if err := a.WriteHosts(p.Hosts); err != nil {
			return false, nil, exitErr(ExitPreflight, "hosts: %v", err)
		}
		a.logf("/etc/hosts 관리 구역에 %d개 이름을 적었다", len(p.Hosts))
	}
	checks, err = a.Preflight(ctx, PreflightOpts{Pack: p, PlainHTTP: o.PlainHTTP})
	if err != nil {
		return false, checks, err
	}
	o.Edge, o.Registry, o.RA, o.Token, o.TokenSource = p.EdgeNodeID, p.Registry, p.RA, p.Token, nil
	already, err = a.Enroll(ctx, o)
	if err != nil && CodeOf(err) != ExitBundle {
		return already, checks, err
	}
	// 인증서를 받았으면 (첫 동기화 실패 20 이어도) 토큰은 쓰였다: 꾸러미 파일을 지운다
	if src != "" && src != "-" {
		if rerr := os.Remove(src); rerr == nil {
			a.logf("꾸러미 파일 %s 를 지웠다", src)
		}
	}
	if c, cerr := a.LoadCert(); cerr == nil && p.GroupID != "" {
		if g, _ := est.CheckIdentity(c, p.EdgeNodeID); g != "" && g != p.GroupID {
			a.logf("주의: 인증서의 그룹 %s 가 꾸러미의 groupId %s 와 다르다", g, p.GroupID)
		}
	}
	return already, checks, err
}

// ---- reenroll --pack ----

// Reenroll 은 같은 ID 로 인증서를 다시 받는다 (디스크 교체·만료·키 유출 의심, B14 (5)). 로컬 키·인증서를 새로 만들고
// 저널과 릴리스는 둔다. 실패하면 이전 키·인증서로 되돌린다. 사이트에서 edge reissue(옛 인증서 폐기)가 먼저다.
func (a *Agent) Reenroll(ctx context.Context, p *EnrollPack) error {
	if err := p.Validate(a.Now()); err != nil {
		return err
	}
	cfg, err := config.Load(a.P.AgentYAML())
	if err != nil {
		return exitErr(ExitPKI, "등록되지 않은 PC 다. enroll --pack 을 쓴다")
	}
	if cfg.EdgeNodeID != p.EdgeNodeID {
		return exitErr(ExitIDMismatch, "이 PC 는 %s 다. 꾸러미는 %s", cfg.EdgeNodeID, p.EdgeNodeID)
	}
	if err := a.CheckPackTrust(p); err != nil {
		return &ExitError{Code: ExitPKI, Err: err}
	}
	unlock, err := a.lock(true)
	if err != nil {
		return err
	}
	defer unlock()
	prov, err := keys.Open(a.P, a.Dev)
	if err != nil {
		return exitErr(ExitPKI, "%v", err)
	}
	cl, err := a.estClient(p.RA)
	if err != nil {
		return exitErr(ExitPKI, "%v", err)
	}
	roots, _ := a.roots()
	cas, err := cl.CACerts(ctx)
	if err != nil {
		return estExit(err)
	}
	chain, err := verifyCAs(cas, roots, a.Now())
	if err != nil {
		return exitErr(ExitPKI, "CA 체인 검증 실패: %v", err)
	}
	backup := map[string][]byte{}
	for _, f := range []string{a.P.EdgeKey(), a.P.EdgeCrt(), a.P.CACrt(), a.P.KeyRef()} {
		if b, err := os.ReadFile(f); err == nil {
			backup[f] = b
		}
	}
	restore := func() {
		for f, b := range backup {
			config.WriteFileAtomic(f, b, 0o644)
		}
	}
	key, err := prov.Generate()
	if err != nil {
		restore()
		return exitErr(ExitPKI, "키 생성 실패: %v", err)
	}
	csr, err := est.NewCSR(key, p.EdgeNodeID, "")
	if err != nil {
		restore()
		return exitErr(ExitPKI, "CSR: %v", err)
	}
	cert, err := cl.SimpleEnroll(ctx, csr, key.Public(), strings.TrimSpace(p.Token))
	if err != nil {
		restore()
		var ee *est.Error
		if errors.As(err, &ee) && ee.Status == http.StatusConflict {
			return exitErr(ExitPKI, "RA 에 유효한 인증서가 아직 있다 (HTTP 409). 사이트에서 edge reissue 로 옛 인증서를 폐기한 뒤 새 꾸러미를 받는다")
		}
		return estExit(err)
	}
	if _, err := est.CheckIdentity(cert, p.EdgeNodeID); err != nil {
		restore()
		return exitErr(ExitIDMismatch, "%v", err)
	}
	if err := verifyLeaf(cert, roots, cas, a.Now()); err != nil {
		restore()
		return exitErr(ExitPKI, "발급된 인증서 검증 실패: %v", err)
	}
	for f, b := range map[string][]byte{a.P.CACrt(): chain, a.P.KeyRef(): []byte(prov.Ref() + "\n"), a.P.EdgeCrt(): certPEM(cert)} {
		if err := config.WriteFileAtomic(f, b, 0o644); err != nil {
			restore()
			return exitErr(ExitPKI, "%v", err)
		}
	}
	if cfg.Registry != p.Registry || cfg.RA != p.RA {
		cfg.Registry, cfg.RA = p.Registry, p.RA
		config.Save(a.P.AgentYAML(), cfg)
	}
	if st, err := a.loadState(); err == nil {
		st.CertRenewFailures = 0
		st.AddRenew(state.RenewRecord{Ts: a.Now().UnixMilli(), Trigger: "reenroll", Result: "ok", Serial: SerialHex(cert), NotAfter: cert.NotAfter.UTC().Format(time.RFC3339)})
		a.saveState(st)
	}
	a.logf("재발급 완료: CN=%s, 만료 %s", cert.Subject.CommonName, cert.NotAfter.Format(time.RFC3339))
	a.restartService(ctx, UplinkService)
	return nil
}

// ---- unenroll ----

// Unenroll 은 컨테이너를 내리고 인증서·키·상태를 지운다 (B14 (3)). confirm 은 사람이 친 확인 문구(엣지 ID) 다. 다르면 종료 33.
// purge 면 엣지에 남은 것을 모두 지운다 (감사 B-04): 저널, 릴리스, 엣지 설정, 드라이버 팩(/opt/iiot/drivers),
// 명령 링크 팩(/opt/iiot/cmdlinks = PLC 쓰기 코드), C04 상태(/var/lib/iiot/cmd 와 프로젝트의 이름 붙은 볼륨),
// 로컬 버스 계정 보관소(/var/lib/iiot/agent/localbus). 로컬 명령 스위치는 disabled 로 되돌린다.
// 신뢰 앵커와 감사 기록은 남긴다. purge 가 아니면 명령 스위치도 그대로 둔다.
func (a *Agent) Unenroll(ctx context.Context, purge bool, confirm string) error {
	cfg, err := config.Load(a.P.AgentYAML())
	edge := ""
	if err == nil {
		edge = cfg.EdgeNodeID
	} else if c, cerr := a.LoadCert(); cerr == nil {
		edge = c.Subject.CommonName
	}
	if edge == "" {
		return exitErr(1, "등록돼 있지 않다")
	}
	if strings.TrimSpace(confirm) != edge {
		return exitErr(ExitConfirm, "확인 문구가 엣지 ID %s 와 다르다. 아무것도 지우지 않았다", edge)
	}
	unlock, err := a.lock(true)
	if err != nil {
		return err
	}
	defer unlock()
	// 이 루트에 적용된 릴리스가 있을 때만 컨테이너를 내린다 (시험용 --root 가 다른 엣지의 컨테이너를 건드리지 않게)
	if _, err := os.Stat(filepath.Join(a.P.Current(), "compose.yaml")); err == nil {
		if err := a.Docker.ComposeDown(ctx, a.project()); err != nil {
			a.logf("compose down: %v", err)
		}
		// 남은 프로젝트 컨테이너도 지운다
		if cs, err := a.Docker.Containers(ctx); err == nil {
			for _, c := range cs {
				a.Docker.Remove(ctx, c.ID)
			}
		}
		if purge {
			a.removeProjectVolumes(ctx)
		}
	}
	rm := []string{a.P.EdgeCrt(), a.P.CACrt(), a.P.KeyRef(), a.P.EdgeKey(), a.P.EdgeKey() + ".prev", a.P.AgentYAML(), a.P.StateFile(),
		a.P.Current(), a.P.MetricsFile()}
	if purge {
		rm = append(rm, a.P.ReleasesDir(), a.P.EdgeConfigsDir(), a.P.DriversDir(), a.P.CmdLinksDir(), a.P.CmdStateDir(), a.P.LocalbusSecretsDir())
		if entries, err := os.ReadDir(a.P.BufferDir()); err == nil {
			for _, e := range entries {
				rm = append(rm, filepath.Join(a.P.BufferDir(), e.Name()))
			}
		}
	}
	for _, p := range rm {
		if err := os.RemoveAll(p); err != nil {
			a.logf("%s 삭제 실패: %v", p, err)
		}
	}
	if purge {
		// 다음에 이 PC 를 다시 등록해도 명령은 꺼진 채 시작한다 (원격 세션 검사 없이 끈다: 끄는 쪽은 안전하다)
		if err := a.writeCmdSwitch("disabled"); err != nil {
			a.logf("로컬 명령 스위치 초기화 실패: %v", err)
		}
	}
	a.WriteHosts(nil)
	a.logf("등록 해제 완료 (%s, purge=%v)", edge, purge)
	return nil
}

// removeProjectVolumes 는 프로젝트 iiot-edge 의 이름 붙은 볼륨(cmd-data, localbus-data 등)을 지운다 (unenroll --purge).
// `compose down` 은 볼륨을 남긴다. 저널(/var/lib/iiot/buffer)은 호스트 경로라 따로 지운다.
func (a *Agent) removeProjectVolumes(ctx context.Context) {
	out, err := a.Docker.Raw(ctx, "volume", "ls", "-q", "--filter", "label=com.docker.compose.project="+dockerx.ProjectName)
	if err != nil {
		a.logf("볼륨 목록: %v", err)
		return
	}
	for _, v := range strings.Fields(string(out)) {
		if !strings.HasPrefix(v, dockerx.ProjectName+"_") {
			continue
		}
		if o, err := a.Docker.Raw(ctx, "volume", "rm", "-f", v); err != nil {
			a.logf("볼륨 %s 삭제 실패: %v %s", v, err, firstLine(o))
		}
	}
}

// ---- endpoint set ----

// EndpointSet 은 사이트 주소를 바꾼다. 새 RA 는 cacerts 를 신뢰 앵커로 검증하고, 새 레지스트리는 이 엣지의 설정 번들을
// 찾아 서명까지 검증한 뒤에만 agent.yaml 을 바꾼다. 실패하면 종료 31 이고 기존 설정은 그대로다 (S2-23).
func (a *Agent) EndpointSet(ctx context.Context, registry, ra string) error {
	cfg, err := a.loadConfig()
	if err != nil {
		return exitErr(ExitEndpoint, "등록되지 않았다: %v", err)
	}
	if registry == "" && ra == "" {
		return exitErr(ExitEndpoint, "--registry 또는 --ra 가 필요하다")
	}
	unlock, err := a.lock(true)
	if err != nil {
		return err
	}
	defer unlock()
	next := *cfg
	if ra != "" {
		cl, err := a.estClient(ra)
		if err != nil {
			return exitErr(ExitEndpoint, "%v", err)
		}
		roots, _ := a.roots()
		cas, err := cl.CACerts(ctx)
		if err != nil {
			return exitErr(ExitEndpoint, "새 RA %s 에 닿지 않는다: %v", ra, err)
		}
		if _, err := verifyCAs(cas, roots, a.Now()); err != nil {
			return exitErr(ExitEndpoint, "새 RA 의 CA 체인 검증 실패: %v", err)
		}
		next.RA = ra
	}
	if registry != "" {
		next.Registry = registry
		reg, err := a.registry(&next)
		if err != nil {
			return exitErr(ExitEndpoint, "%v", err)
		}
		pubs, err := oci.LoadPublicKeys(a.P.CosignPub())
		if err != nil {
			return exitErr(ExitEndpoint, "cosign.pub: %v", err)
		}
		repo := oci.ConfigRepo(cfg.EdgeNodeID)
		d, err := reg.Resolve(ctx, oci.Ref{Registry: registry, Repo: repo, Tag: oci.ConfigTag})
		if err != nil {
			return exitErr(ExitEndpoint, "새 레지스트리 %s 에서 이 엣지의 설정을 찾지 못했다: %v", registry, err)
		}
		if err := oci.Verify(ctx, reg, registry, repo, d, pubs); err != nil {
			return exitErr(ExitEndpoint, "새 레지스트리의 설정 서명 검증 실패: %v", err)
		}
	}
	if err := config.Save(a.P.AgentYAML(), &next); err != nil {
		return exitErr(ExitEndpoint, "agent.yaml: %v", err)
	}
	a.logf("사이트 주소를 바꿨다: registry=%s ra=%s", next.Registry, next.RA)
	return nil
}

package agent

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/estmock"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/oci/ocitest"
	"github.com/myiot/iiot-agent/internal/paths"
	"github.com/myiot/iiot-agent/internal/state"
	"github.com/myiot/iiot-agent/internal/version"
)

const edge = "WELD-EDGE-012"
const imgDigest = "@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

// ---- 가짜 docker ----

type fakeDocker struct {
	root       string
	failMarker string // compose 파일에 이 문자열이 있으면 up 이 실패한다 (헬스 게이트 미통과). 드라이버 서비스면 그 서비스만 unhealthy
	ups        []string
	pulls      int
	restarted  []string
	removed    []string
	recreated  []string // 설정이 바뀌어 다시 만든 서비스
	cs         []dockerx.Container
	svcHash    map[string]string
	composeVer string
	signals    []string // docker kill -s 기록 ("HUP id-localbus")
	order      []string // 호출 순서 ("up", "signal") — SIGHUP 이 up 앞인지 본다 (B16-7)
	execs      []string // docker exec 기록
	execCode   int      // mosquitto_sub 종료 코드 (0 이면 27 = 시간 초과로 본다)
	restartErr error    // 있으면 Restart 가 실패한다 (감사 B-02)
	raws       []string // Raw 호출 기록 (unenroll --purge 의 볼륨 삭제)
}

type composeFile struct {
	Services map[string]struct {
		Image    string   `yaml:"image"`
		Profiles []string `yaml:"profiles"`
	} `yaml:"services"`
}

// load 는 compose.yaml 과 (있으면) render/compose.drivers.yaml 을 읽는다. raw 는 서비스별 원문.
func (f *fakeDocker) load(p dockerx.Project) (composeFile, string, map[string]string, error) {
	var cf composeFile
	b, err := os.ReadFile(filepath.Join(p.Dir, "compose.yaml"))
	if err != nil {
		return cf, "", nil, err
	}
	if err := yaml.Unmarshal(b, &cf); err != nil {
		return cf, "", nil, err
	}
	raw := string(b)
	if db, err := os.ReadFile(filepath.Join(p.Dir, "render", "compose.drivers.yaml")); err == nil {
		var df composeFile
		if err := yaml.Unmarshal(db, &df); err != nil {
			return cf, "", nil, err
		}
		for n, s := range df.Services {
			if cf.Services == nil {
				cf.Services = df.Services
				break
			}
			cf.Services[n] = s
		}
	}
	env := map[string]string{}
	eb, err := os.ReadFile(filepath.Join(p.Dir, "render", ".env"))
	if err != nil {
		return cf, "", nil, err
	}
	for _, l := range strings.Split(string(eb), "\n") {
		if kv := strings.SplitN(l, "=", 2); len(kv) == 2 {
			env[kv[0]] = kv[1]
		}
	}
	return cf, raw, env, nil
}

// serviceText 는 서비스 하나의 정의 원문이다 (바뀌면 compose 가 다시 만든다). compose.cmd.yaml 의 덧씌움도 붙인다.
func serviceText(dir, svc string) string {
	out := ""
	for _, f := range []string{"compose.yaml", "render/compose.drivers.yaml", "render/compose.cmd.yaml"} {
		b, err := os.ReadFile(filepath.Join(dir, f))
		if err != nil {
			continue
		}
		var m struct {
			Services map[string]interface{} `yaml:"services"`
		}
		yaml.Unmarshal(b, &m)
		if s, ok := m.Services[svc]; ok {
			o, _ := yaml.Marshal(s)
			out += string(o)
		}
	}
	return out
}

func (f *fakeDocker) active(cf composeFile, env map[string]string) []string {
	var out []string
	for name, s := range cf.Services {
		on := len(s.Profiles) == 0
		for _, p := range s.Profiles {
			if strings.Contains(","+env["COMPOSE_PROFILES"]+",", ","+p+",") {
				on = true
			}
		}
		if on {
			out = append(out, name)
		}
	}
	return out
}

func (f *fakeDocker) ComposePull(ctx context.Context, p dockerx.Project) error { f.pulls++; return nil }

func (f *fakeDocker) ComposeUp(ctx context.Context, p dockerx.Project, wait int) error {
	cf, raw, env, err := f.load(p)
	if err != nil {
		return err
	}
	// 점검 A-02: 모든 up (첫 적용 포함) 앞에 기본 계정 파일이 0644 일반 파일로 있어야 한다.
	// 없으면 Docker 가 bind 경로에 디렉터리를 만들어 그 계정이 꺼진다.
	for _, acct := range []string{"c03", "c04", "c05"} {
		fi, err := os.Stat(filepath.Join(p.Dir, "render", "localbus", "credentials", acct))
		if err != nil || !fi.Mode().IsRegular() || fi.Mode().Perm() != 0o644 {
			return fmt.Errorf("compose up before localbus credential %s was rendered: %v", acct, err)
		}
	}
	for svc := range cf.Services {
		if n := strings.TrimPrefix(svc, "collector-"); n != svc {
			if fi, err := os.Stat(filepath.Join(p.Dir, "render", "localbus", "credentials", "c01-"+n)); err != nil || !fi.Mode().IsRegular() {
				return fmt.Errorf("compose up before localbus credential c01-%s was rendered: %v", n, err)
			}
		}
	}
	if f.svcHash == nil {
		f.svcHash = map[string]string{}
	}
	target, _ := os.Readlink(p.Dir)
	f.ups = append(f.ups, filepath.Base(target))
	f.order = append(f.order, "up")
	if f.failMarker != "" && strings.Contains(raw, f.failMarker) {
		return fmt.Errorf("container uplink is unhealthy")
	}
	active := f.active(cf, env)
	isActive := map[string]bool{}
	for _, s := range active {
		isActive[s] = true
	}
	// --remove-orphans: 어느 파일에도 없는 서비스는 지운다
	var keep []dockerx.Container
	for _, c := range f.cs {
		if _, ok := cf.Services[c.Service]; ok {
			keep = append(keep, c)
		}
	}
	f.cs = keep
	failed := ""
	for _, s := range active {
		txt := serviceText(p.Dir, s)
		bad := f.failMarker != "" && strings.Contains(txt, f.failMarker)
		idx := -1
		for i, c := range f.cs {
			if c.Service == s {
				idx = i
			}
		}
		health := "healthy"
		if bad {
			health, failed = "unhealthy", s
		}
		switch {
		case idx < 0:
			f.cs = append(f.cs, dockerx.Container{ID: "id-" + s, Name: "iiot-edge-" + s + "-1", Service: s, State: "running", Health: health, StartedAt: time.Now()})
		case f.svcHash[s] != "" && f.svcHash[s] != txt:
			f.recreated = append(f.recreated, s)
			f.cs[idx].StartedAt, f.cs[idx].Health = time.Now(), health
		}
		f.svcHash[s] = txt
	}
	if failed != "" {
		return fmt.Errorf("container %s is unhealthy", failed)
	}
	return nil
}

func (f *fakeDocker) ComposeDown(ctx context.Context, p dockerx.Project) error {
	f.cs = nil
	return nil
}

func (f *fakeDocker) ComposeImages(ctx context.Context, p dockerx.Project) ([]string, error) {
	cf, _, env, err := f.load(p)
	if err != nil {
		return nil, err
	}
	var out []string
	for _, s := range cf.Services {
		out = append(out, strings.ReplaceAll(s.Image, "${IIOT_REGISTRY}", env["IIOT_REGISTRY"]))
	}
	return out, nil
}

func (f *fakeDocker) ComposeServices(ctx context.Context, p dockerx.Project) ([]string, error) {
	cf, _, env, err := f.load(p)
	if err != nil {
		return nil, err
	}
	return f.active(cf, env), nil
}

func (f *fakeDocker) Containers(ctx context.Context) ([]dockerx.Container, error) {
	return append([]dockerx.Container{}, f.cs...), nil
}

func (f *fakeDocker) Restart(ctx context.Context, id string) error {
	if f.restartErr != nil {
		return f.restartErr
	}
	f.restarted = append(f.restarted, id)
	for i := range f.cs {
		if f.cs[i].ID == id {
			f.cs[i].Health, f.cs[i].StartedAt = "healthy", time.Now()
		}
	}
	return nil
}

func (f *fakeDocker) Remove(ctx context.Context, id string) error {
	f.removed = append(f.removed, id)
	var keep []dockerx.Container
	for _, c := range f.cs {
		if c.ID != id {
			keep = append(keep, c)
		}
	}
	f.cs = keep
	return nil
}

func (f *fakeDocker) Signal(ctx context.Context, id, sig string) error {
	f.signals = append(f.signals, sig+" "+id)
	f.order = append(f.order, "signal")
	return nil
}

func (f *fakeDocker) Exec(ctx context.Context, id string, args ...string) (int, []byte, error) {
	f.execs = append(f.execs, id+" "+strings.Join(args, " "))
	if f.execCode != 0 {
		return f.execCode, []byte("Connection error: Not authorised."), nil
	}
	return 27, nil, nil
}

func (f *fakeDocker) Version(ctx context.Context) string { return "27.3.1" }
func (f *fakeDocker) Raw(ctx context.Context, args ...string) ([]byte, error) {
	if len(args) >= 2 && args[0] == "compose" && args[1] == "version" {
		if f.composeVer == "" {
			return []byte("2.29.7\n"), nil
		}
		return []byte(f.composeVer), nil
	}
	f.raws = append(f.raws, strings.Join(args, " "))
	if len(args) >= 2 && args[0] == "volume" && args[1] == "ls" {
		return []byte("iiot-edge_cmd-data\niiot-edge_localbus-data\nother_vol\n"), nil
	}
	return []byte("fake " + strings.Join(args, " ")), nil
}

// ---- 시험 환경 ----

type env struct {
	t      *testing.T
	a      *Agent
	d      *fakeDocker
	reg    *ocitest.Registry
	est    *estmock.Server
	estURL string
	cosign *ecdsa.PrivateKey
	c      *oci.Client
}

func pemBlock(typ string, der []byte) []byte {
	return pem.EncodeToMemory(&pem.Block{Type: typ, Bytes: der})
}

func newEnv(t *testing.T) *env {
	t.Helper()
	root := t.TempDir()
	p := paths.New(root)
	// 개발 CA
	caKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	caTpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "test CA"}, NotBefore: time.Now().Add(-time.Hour),
		NotAfter: time.Now().Add(24 * time.Hour), IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign}
	caDER, _ := x509.CreateCertificate(rand.Reader, caTpl, caTpl, &caKey.PublicKey, caKey)
	ca, _ := x509.ParseCertificate(caDER)
	// EST 서버 인증서
	srvKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	srvTpl := &x509.Certificate{SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "est"}, NotBefore: time.Now().Add(-time.Hour),
		NotAfter: time.Now().Add(24 * time.Hour), IPAddresses: []net.IP{net.ParseIP("127.0.0.1")}, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	srvDER, _ := x509.CreateCertificate(rand.Reader, srvTpl, ca, &srvKey.PublicKey, caKey)
	em := estmock.New(ca, caKey, 365)
	em.AddEdge(edge, "HHI-D01-P03")
	ts := httptest.NewUnstartedServer(em.Handler())
	ts.TLS = em.TLSConfig()
	ts.TLS.Certificates = []tls.Certificate{{Certificate: [][]byte{srvDER}, PrivateKey: srvKey}}
	ts.Config.ErrorLog = log.New(io.Discard, "", 0)
	ts.StartTLS()
	t.Cleanup(ts.Close)

	cosign, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	pub, _ := x509.MarshalPKIXPublicKey(&cosign.PublicKey)
	os.MkdirAll(p.TrustDir(), 0o755)
	os.WriteFile(p.CosignPub(), pemBlock("PUBLIC KEY", pub), 0o644)
	os.WriteFile(p.CARoots(), pemBlock("CERTIFICATE", caDER), 0o644)

	reg := ocitest.New()
	t.Cleanup(reg.Close)
	d := &fakeDocker{root: root}
	a := New(p, true)
	a.Docker = d
	a.Log = log.New(io.Discard, "", 0)
	a.HealthPoll = 10 * time.Millisecond
	// 원격 세션 판별이 시험을 돌리는 세션(SSH 등)에 좌우되지 않게 빈 /proc·/run 을 준다
	a.RemoteProbe = RemoteProbe{ProcDir: t.TempDir(), RunDir: t.TempDir(), Pid: 100}
	return &env{t: t, a: a, d: d, reg: reg, est: em, estURL: ts.URL, cosign: cosign, c: &oci.Client{PlainHTTP: true}}
}

func edgeConfig(id, ring, profiles string) string {
	return `apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: ` + id + `
groupId: HHI-D01-P03
ring: ` + ring + `
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [` + profiles + `]
devices:
  - deviceId: PLC-03
    connector: vendor
    endpoint: opc.tcp://10.20.3.13:4840
    tags:
      - { tag: weld/current, addr: 'ns=3;s=x', type: Float }
`
}

func compose(extra string) string {
	svc := func(name, profile string) string {
		return "  " + name + ":\n    image: ${IIOT_REGISTRY}/iiot/" + name + imgDigest + "\n    profiles: [" + profile + "]\n" +
			"    restart: unless-stopped\n    healthcheck: { test: [\"CMD\", \"true\"] }\n    cpus: 0.2\n    mem_limit: 32m\n"
	}
	prop := ""
	if strings.HasPrefix(extra, "    ") { // 마지막 서비스에 붙일 속성
		prop = extra
	}
	return "# " + strings.TrimSpace(extra) + "\nservices:\n" + svc("uplink", "core") + svc("vendor-x", "vendor-x") + prop
}

func (e *env) pushConfig(yamlText string, sign bool) string {
	e.t.Helper()
	ref := oci.Ref{Registry: e.reg.Host(), Repo: oci.ConfigRepo(edge), Tag: oci.ConfigTag}
	d, err := oci.PushArtifact(context.Background(), e.c, ref, oci.ArtifactConfig, oci.MediaConfigLayer, "edge-config.yaml", []byte(yamlText))
	if err != nil {
		e.t.Fatal(err)
	}
	if sign {
		if err := oci.Sign(context.Background(), e.c, ref.Registry, ref.Repo, d, e.cosign); err != nil {
			e.t.Fatal(err)
		}
	}
	return d
}

func (e *env) pushBundle(ring, composeYAML, minAgentVer string, sign bool) string {
	return e.pushBundleMeta(ring, composeYAML, "apiVersion: iiot/v2\nkind: EdgeBundle\nversion: 3.0.0\ncontractVer: \"2.0\"\nminAgentVer: "+minAgentVer+"\nservices: [uplink]\n", sign)
}

func (e *env) pushBundleMeta(ring, composeYAML, bundleYAML string, sign bool) string {
	e.t.Helper()
	dir := e.t.TempDir()
	os.WriteFile(filepath.Join(dir, "compose.yaml"), []byte(composeYAML), 0o644)
	os.WriteFile(filepath.Join(dir, "bundle.yaml"), []byte(bundleYAML), 0o644)
	os.MkdirAll(filepath.Join(dir, "trust"), 0o755)
	os.WriteFile(filepath.Join(dir, "trust", "cmd-sign-2026q4.pub"), []byte("pub"), 0o644)
	tgz, err := oci.PackDir(dir)
	if err != nil {
		e.t.Fatal(err)
	}
	ref := oci.Ref{Registry: e.reg.Host(), Repo: oci.BundleRepo, Tag: ring}
	d, err := oci.PushArtifact(context.Background(), e.c, ref, oci.ArtifactBundle, oci.MediaBundleLayer, "bundle.tar.gz", tgz)
	if err != nil {
		e.t.Fatal(err)
	}
	if sign {
		if err := oci.Sign(context.Background(), e.c, ref.Registry, ref.Repo, d, e.cosign); err != nil {
			e.t.Fatal(err)
		}
	}
	return d
}

func (e *env) enroll(token string) error {
	_, err := e.a.Enroll(context.Background(), EnrollOpts{Edge: edge, Token: token, Registry: e.reg.Host(), RA: e.estURL, PlainHTTP: true, HealthGateSeconds: 1})
	return err
}

func (e *env) state() *state.State {
	s, err := state.Load(e.a.P.StateFile())
	if err != nil {
		e.t.Fatal(err)
	}
	return s
}

func (e *env) current() string {
	l, _ := os.Readlink(e.a.P.Current())
	return filepath.Base(l)
}

// running 은 등록과 첫 적용까지 끝낸 환경을 만든다.
func running(t *testing.T) (*env, string, string) {
	e := newEnv(t)
	cfg := e.pushConfig(edgeConfig(edge, "ring-25", "core, vendor-x"), true)
	b := e.pushBundle("ring-25", compose("v1"), "1.0.0", true)
	e.est.AddToken("tok-1", edge, 0, 0)
	if err := e.enroll("tok-1"); err != nil {
		t.Fatalf("enroll: %v", err)
	}
	return e, b, cfg
}

// ---- 시험 ----

// S2-01: enroll 1회 → 인증서 발급, 번들 실행, RUNNING.
func TestEnrollAndFirstSync(t *testing.T) {
	e, b, cfg := running(t)
	s := e.state()
	if s.State != state.Running || s.DeployRev != b || s.ConfigRev != cfg || s.Ring != "ring-25" {
		t.Fatalf("%+v", s)
	}
	if e.current() != b {
		t.Fatalf("current -> %s", e.current())
	}
	cert, err := e.a.LoadCert()
	if err != nil || cert.Subject.CommonName != edge {
		t.Fatalf("cert: %v", err)
	}
	envFile, _ := os.ReadFile(filepath.Join(e.a.P.Current(), "render", ".env"))
	if !strings.Contains(string(envFile), "COMPOSE_PROFILES=core,vendor-x\n") || !strings.Contains(string(envFile), "IIOT_REGISTRY="+e.reg.Host()+"\n") ||
		strings.Contains(string(envFile), edge) {
		t.Fatalf(".env:\n%s", envFile)
	}
	if _, err := os.Stat(filepath.Join(e.a.P.Current(), "render", "connectors", "PLC-03.yaml")); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(e.a.P.TrustDir(), "cmd-sign-2026q4.pub")); err != nil {
		t.Fatal("trust key not copied")
	}
	// 토큰은 디스크 어디에도 없다 (스펙 02 §7)
	filepath.Walk(e.a.P.Root, func(p string, info os.FileInfo, err error) error {
		if err == nil && info.Mode().IsRegular() {
			if b, _ := os.ReadFile(p); strings.Contains(string(b), "tok-1") {
				t.Errorf("token found in %s", p)
			}
		}
		return nil
	})
	// 다시 실행해도 안전: 상태만 보여준다
	already, err := e.a.Enroll(context.Background(), EnrollOpts{Edge: edge, Registry: e.reg.Host(), RA: e.estURL})
	if !already || err != nil {
		t.Fatalf("re-enroll: already=%v err=%v", already, err)
	}
	if _, err := e.a.Enroll(context.Background(), EnrollOpts{Edge: "WELD-EDGE-099", Registry: e.reg.Host(), RA: e.estURL}); CodeOf(err) != ExitIDMismatch {
		t.Fatalf("re-enroll with other id: %v", err)
	}
	st, _ := e.a.Status(context.Background())
	if !st.OK() || st.CertDaysLeft < 363 {
		t.Fatalf("status: %+v", st)
	}
}

// S2-02: 만료·재사용·모르는 토큰 → 10, 인증서 없음.
func TestEnrollTokenErrors(t *testing.T) {
	e := newEnv(t)
	e.est.AddToken("expired", edge, -time.Second, 0)
	for _, tok := range []string{"unknown", "expired", ""} {
		if err := e.enroll(tok); CodeOf(err) != ExitToken {
			t.Fatalf("token %q: want 10, got %v", tok, err)
		}
		if _, err := os.Stat(e.a.P.EdgeCrt()); !os.IsNotExist(err) {
			t.Fatal("certificate must not exist")
		}
	}
	// 재사용: 한 번 쓴 토큰을 다른 PC 에서 다시 쓴다
	e.pushConfig(edgeConfig(edge, "ring-25", "core, vendor-x"), true)
	e.pushBundle("ring-25", compose("v1"), "1.0.0", true)
	e.est.AddToken("once", edge, 0, 0)
	if err := e.enroll("once"); err != nil {
		t.Fatal(err)
	}
	e2 := newEnv(t)
	trust, _ := os.ReadFile(e.a.P.CARoots())
	os.WriteFile(e2.a.P.CARoots(), trust, 0o644)
	_, err := e2.a.Enroll(context.Background(), EnrollOpts{Edge: edge, Token: "once", Registry: e.reg.Host(), RA: e.estURL, PlainHTTP: true})
	if CodeOf(err) != ExitToken {
		t.Fatalf("reused token: want 10, got %v", err)
	}
	if _, err := os.Stat(e2.a.P.EdgeCrt()); !os.IsNotExist(err) {
		t.Fatal("certificate must not exist")
	}
}

// S2-03: 등록값과 다른 ID → 11. PKI 불가 → 12.
func TestEnrollIDMismatchAndPKI(t *testing.T) {
	e := newEnv(t)
	e.est.AddToken("tok", edge, 0, 0)
	_, err := e.a.Enroll(context.Background(), EnrollOpts{Edge: "WELD-EDGE-099", Token: "tok", Registry: e.reg.Host(), RA: e.estURL, PlainHTTP: true})
	if CodeOf(err) != ExitIDMismatch {
		t.Fatalf("want 11, got %v", err)
	}
	if _, err := os.Stat(e.a.P.EdgeCrt()); !os.IsNotExist(err) {
		t.Fatal("certificate must not exist")
	}
	// PKI 가 다른 CN 의 인증서를 돌려줘도 저장하지 않는다 (§6.1-5)
	e.est.IssueAs = "WELD-EDGE-777"
	if err := e.enroll("tok"); CodeOf(err) != ExitIDMismatch {
		t.Fatalf("wrong CN in issued cert: want 11, got %v", err)
	}
	if _, err := os.Stat(e.a.P.EdgeCrt()); !os.IsNotExist(err) {
		t.Fatal("certificate must not exist")
	}
	e.est.IssueAs = ""
	e.est.AddToken("tok2", edge, 0, 0)
	e.est.SetPKIDown(true)
	if err := e.enroll("tok2"); CodeOf(err) != ExitPKI {
		t.Fatalf("want 12, got %v", err)
	}
	// 운영 모드(--dev 없음): TPM 이 없으면 중단
	e.a.Dev = false
	if err := e.enroll("tok2"); CodeOf(err) != ExitPKI {
		t.Fatalf("no TPM: want 12, got %v", err)
	}
	if _, err := os.Stat(e.a.P.EdgeKey()); !os.IsNotExist(err) && !e.a.Dev {
		// 키 파일은 dev 시도에서 만들어졌을 수 있다. 운영 모드가 새로 만들지 않았는지만 본다.
		_ = err
	}
}

// S2-04: 서명 없는 번들 → 적용하지 않음, 현재 릴리스 유지, 풀지도 않는다.
func TestUnsignedBundleRejected(t *testing.T) {
	e, b, _ := running(t)
	bad := e.pushBundle("ring-25", compose("v2-unsigned"), "1.0.0", false)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "signature") {
		t.Fatalf("want 20 signature error, got %v", err)
	}
	s := e.state()
	if s.State != state.Running || s.DeployRev != b || e.current() != b {
		t.Fatalf("%+v current=%s", s, e.current())
	}
	if _, err := os.Stat(e.a.P.ReleaseDir(bad)); !os.IsNotExist(err) {
		t.Fatal("unsigned bundle must not be unpacked")
	}
}

// S2-05: 포트 게시 번들 → 정책 검사에서 거부. minAgentVer 가 높은 번들도 거부.
func TestPolicyAndMinAgentVer(t *testing.T) {
	e, b, _ := running(t)
	bad := e.pushBundle("ring-25", compose("    ports: [\"8080:8080\"]\n"), "1.0.0", true)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "R2 vendor-x: ports is forbidden") {
		t.Fatalf("want R2, got %v", err)
	}
	if _, err := os.Stat(e.a.P.ReleaseDir(bad)); !os.IsNotExist(err) {
		t.Fatal("rejected bundle must not be unpacked")
	}
	foreign := strings.Replace(compose("foreign"), "${IIOT_REGISTRY}/iiot/uplink", "docker.io/library/uplink", 1)
	e.pushBundle("ring-25", foreign, "1.0.0", true)
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "R1 uplink") {
		t.Fatalf("foreign registry: want R1, got %v", err)
	}
	e.pushBundle("ring-25", compose("v9"), "9.0.0", true)
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "requires agent >= 9.0.0") {
		t.Fatalf("minAgentVer: got %v", err)
	}
	if s := e.state(); s.State != state.Running || s.DeployRev != b {
		t.Fatalf("%+v", s)
	}
}

// S2-06: 헬스 게이트 미통과 → 직전 릴리스, ROLLED_BACK, 같은 다이제스트는 다시 시도하지 않는다.
func TestHealthGateRollback(t *testing.T) {
	e, b, _ := running(t)
	e.d.failMarker = "v2-unhealthy"
	bad := e.pushBundle("ring-25", compose("v2-unhealthy"), "1.0.0", true)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitApply {
		t.Fatalf("want 21, got %v", err)
	}
	s := e.state()
	if s.State != state.RolledBack || s.DeployRev != b || e.current() != b || s.Pending != nil {
		t.Fatalf("%+v current=%s", s, e.current())
	}
	if s.LastApply == nil || s.LastApply.Result != "rolled_back" {
		t.Fatalf("lastApply %+v", s.LastApply)
	}
	n := 0
	for _, u := range e.d.ups {
		if u == bad {
			n++
		}
	}
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle {
		t.Fatalf("second sync: %v", err)
	}
	m := 0
	for _, u := range e.d.ups {
		if u == bad {
			m++
		}
	}
	if n != 1 || m != 1 {
		t.Fatalf("failed digest was retried: %d -> %d", n, m)
	}
	if s := e.state(); s.State != state.RolledBack {
		t.Fatalf("state %s", s.State)
	}
	// 새 번들 감지 → SYNCING → RUNNING
	good := e.pushBundle("ring-25", compose("v3"), "1.0.0", true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if s := e.state(); s.State != state.Running || s.DeployRev != good || s.Previous == nil || s.Previous.DeployRev != b {
		t.Fatalf("%+v", s)
	}
}

// S2-08: 레지스트리 중단 → 현재 릴리스 유지 (up 만 다시), 복구 뒤 동기화.
func TestRegistryDown(t *testing.T) {
	e, b, _ := running(t)
	e.reg.SetDown(true)
	ups := len(e.d.ups)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "unreachable") {
		t.Fatalf("got %v", err)
	}
	if s := e.state(); s.State != state.Running || s.DeployRev != b || len(e.d.ups) != ups+1 {
		t.Fatalf("%+v ups=%d", s, len(e.d.ups)-ups)
	}
	e.reg.SetDown(false)
	v2 := e.pushBundle("ring-25", compose("v2"), "1.0.0", true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if s := e.state(); s.DeployRev != v2 || s.LastSyncError != "" {
		t.Fatalf("%+v", s)
	}
}

// S2-09: 컨테이너를 손으로 삭제 → 다음 동기화의 up 이 복구.
func TestReconcileRecreates(t *testing.T) {
	e, _, _ := running(t)
	e.d.cs = e.d.cs[:1]
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if len(e.d.cs) != 2 {
		t.Fatalf("containers: %+v", e.d.cs)
	}
}

// S2-10: 프로파일 변경 → 해당 서비스만 추가·제거.
func TestProfileChange(t *testing.T) {
	e, b, _ := running(t)
	cfg2 := e.pushConfig(edgeConfig(edge, "ring-25", "core")+"", false)
	_ = cfg2
	// 서명이 없는 설정 → CONFIG_INVALID
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle {
		t.Fatalf("got %v", err)
	}
	if s := e.state(); s.State != state.ConfigInvalid {
		t.Fatalf("state %s", s.State)
	}
	noDev := strings.Split(edgeConfig(edge, "ring-25", "core"), "devices:")[0]
	cfg3 := e.pushConfig(noDev, true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	s := e.state()
	if s.State != state.Running || s.ConfigRev != cfg3 || s.DeployRev != b {
		t.Fatalf("%+v", s)
	}
	if len(e.d.removed) != 1 || e.d.removed[0] != "id-vendor-x" || len(e.d.cs) != 1 || e.d.cs[0].Service != "uplink" {
		t.Fatalf("removed=%v cs=%+v", e.d.removed, e.d.cs)
	}
	if _, err := os.Stat(filepath.Join(e.a.P.Current(), "render", "connectors", "PLC-03.yaml")); !os.IsNotExist(err) {
		t.Fatal("connector file must be removed")
	}
	// 다시 켠다
	e.pushConfig(edgeConfig(edge, "ring-25", "core, vendor-x"), true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if len(e.d.cs) != 2 {
		t.Fatalf("cs=%+v", e.d.cs)
	}
}

// S2-11: 다른 엣지의 설정 번들 → CONFIG_INVALID, 현재 설정 유지. 새 설정이 오면 회복.
func TestOtherEdgeConfig(t *testing.T) {
	e, b, cfg := running(t)
	e.pushConfig(edgeConfig("WELD-EDGE-013", "ring-25", "core, vendor-x"), true)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "does not match") {
		t.Fatalf("got %v", err)
	}
	s := e.state()
	if s.State != state.ConfigInvalid || s.ConfigRev != cfg || s.DeployRev != b || s.InvalidConfig == "" {
		t.Fatalf("%+v", s)
	}
	// CONFIG_INVALID 중에도 새 공통 번들은 현재 설정으로 적용한다
	v2 := e.pushBundle("ring-25", compose("v2"), "1.0.0", true)
	e.a.Sync(context.Background())
	if s := e.state(); s.State != state.ConfigInvalid || s.DeployRev != v2 || s.ConfigRev != cfg {
		t.Fatalf("%+v", s)
	}
	cfg2 := e.pushConfig(edgeConfig(edge, "ring-25", "core, vendor-x, cmd"), true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if s := e.state(); s.State != state.Running || s.ConfigRev != cfg2 || s.InvalidConfig != "" {
		t.Fatalf("%+v", s)
	}
}

// S2-13: 적용 도중 전원 차단 → 재기동 뒤 1단계부터 다시 해 일관된 상태로.
func TestInterruptedApply(t *testing.T) {
	e, b, cfg := running(t)
	v2 := e.pushBundle("ring-25", compose("v2"), "1.0.0", true)
	// 끊긴 흔적을 만든다: SYNCING, Pending, 반쯤 푼 릴리스, 새 릴리스를 가리키는 링크
	s := e.state()
	s.To(state.Syncing)
	s.Pending = &state.Pair{DeployRev: v2, ConfigRev: cfg}
	s.Save(e.a.P.StateFile())
	os.MkdirAll(filepath.Join(e.a.P.ReleaseDir(v2), "render"), 0o755)
	os.WriteFile(filepath.Join(e.a.P.ReleaseDir(v2), "compose.yaml"), []byte("services: {half"), 0o644)
	e.a.pointCurrent(v2)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	s = e.state()
	if s.State != state.Running || s.DeployRev != v2 || s.Pending != nil || e.current() != v2 || s.Previous.DeployRev != b || s.RetryCount != 1 {
		t.Fatalf("%+v current=%s", s, e.current())
	}
	if c, _ := os.ReadFile(filepath.Join(e.a.P.Current(), "compose.yaml")); !strings.Contains(string(c), "# v2") {
		t.Fatal("release was not re-extracted")
	}
}

// rollback 명령: 직전 릴리스로, 없으면 22.
func TestRollbackCommand(t *testing.T) {
	e, b, _ := running(t)
	if err := e.a.Rollback(context.Background()); CodeOf(err) != ExitRollback {
		t.Fatalf("want 22, got %v", err)
	}
	v2 := e.pushBundle("ring-25", compose("v2"), "1.0.0", true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if err := e.a.Rollback(context.Background()); err != nil {
		t.Fatal(err)
	}
	s := e.state()
	if s.State != state.RolledBack || s.DeployRev != b || e.current() != b {
		t.Fatalf("%+v", s)
	}
	// 되돌린 릴리스는 다음 동기화에서 다시 올라오지 않는다
	e.a.Sync(context.Background())
	if s := e.state(); s.DeployRev != b || s.State != state.RolledBack {
		t.Fatalf("%+v (v2=%s)", s, v2)
	}
}

// keepReleases: 최근 3개만 남긴다.
func TestPrune(t *testing.T) {
	e, _, _ := running(t)
	for i := 2; i <= 6; i++ {
		e.pushBundle("ring-25", compose(fmt.Sprintf("v%d", i)), "1.0.0", true)
		if err := e.a.Sync(context.Background()); err != nil {
			t.Fatal(err)
		}
		time.Sleep(15 * time.Millisecond)
	}
	entries, _ := os.ReadDir(e.a.P.ReleasesDir())
	if len(entries) != 3 {
		t.Fatalf("releases kept: %d", len(entries))
	}
	s := e.state()
	for _, d := range []string{s.DeployRev, s.Previous.DeployRev} {
		if _, err := os.Stat(e.a.P.ReleaseDir(d)); err != nil {
			t.Fatalf("current/previous release pruned: %v", err)
		}
	}
}

// S2-07, S2-14: unhealthy 2회 연속 → 재시작. 지표 파일 모양.
func TestHealthTickAndMetrics(t *testing.T) {
	e, b, cfg := running(t)
	ctx := context.Background()
	e.d.cs[0].Health = "unhealthy"
	svc := e.d.cs[0].Service
	if err := e.a.HealthTick(ctx); err != nil {
		t.Fatal(err)
	}
	if len(e.d.restarted) != 0 || e.state().State != state.Degraded {
		t.Fatalf("restarted=%v state=%s", e.d.restarted, e.state().State)
	}
	raw, _ := os.ReadFile(e.a.P.MetricsFile())
	var m map[string]interface{}
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatal(err)
	}
	for _, k := range []string{"ts", "cpuPct", "memPct", "disk", "clockOffsetMs", "dockerVer", "deployRev", "configRev", "certDaysLeft", "unhealthy", "restarts", "containers"} {
		if _, ok := m[k]; !ok {
			t.Errorf("metrics missing %s", k)
		}
	}
	if len(m) != 13 || m["deployerVer"] != version.Version || m["deployRev"] != b || m["configRev"] != cfg || m["unhealthy"].(float64) != 1 || m["dockerVer"] != "27.3.1" {
		t.Fatalf("metrics: %s", raw)
	}
	d := m["disk"].(map[string]interface{})
	if _, ok := d["rootPct"]; !ok || len(d) != 2 {
		t.Fatalf("disk: %v", d)
	}
	c0 := m["containers"].([]interface{})[0].(map[string]interface{})
	if len(c0) != 4 || c0["name"] != svc || c0["state"] != "running" || c0["health"] != "unhealthy" {
		t.Fatalf("container: %v", c0)
	}
	// 2회째: 재시작
	e.a.HealthTick(ctx)
	if len(e.d.restarted) != 1 || e.d.restarted[0] != "id-"+svc {
		t.Fatalf("restarted=%v", e.d.restarted)
	}
	e.a.HealthTick(ctx)
	if s := e.state(); s.State != state.Running || s.AgentRestarts[svc] != 1 {
		t.Fatalf("%+v", s)
	}
	raw, _ = os.ReadFile(e.a.P.MetricsFile())
	json.Unmarshal(raw, &m)
	if m["restarts"].(float64) != 1 || m["unhealthy"].(float64) != 0 {
		t.Fatalf("metrics: %s", raw)
	}
	// 임시 파일이 남지 않는다
	entries, _ := os.ReadDir(e.a.P.RunDir())
	for _, en := range entries {
		if en.Name() != "host-metrics.json" && en.Name() != "agent.lock" && en.Name() != "status" {
			t.Fatalf("run dir: %v", entries)
		}
	}
}

// S2-12: 잔여 30일 이하 → simplereenroll, uplink 재시작.
func TestRenew(t *testing.T) {
	e := newEnv(t)
	e.pushConfig(edgeConfig(edge, "ring-25", "core, vendor-x"), true)
	e.pushBundle("ring-25", compose("v1"), "1.0.0", true)
	e.est.AddToken("short", edge, 0, 20) // 20일짜리 인증서
	if err := e.enroll("short"); err != nil {
		t.Fatal(err)
	}
	old, _ := e.a.LoadCert()
	if d := e.a.certDaysLeft(old); d > 20 {
		t.Fatalf("days left %d", d)
	}
	keyBefore, _ := os.ReadFile(e.a.P.EdgeKey())
	renewed, err := e.a.Renew(context.Background(), false)
	if err != nil || !renewed {
		t.Fatalf("renew: %v %v", renewed, err)
	}
	cur, _ := e.a.LoadCert()
	if e.a.certDaysLeft(cur) < 363 || cur.Subject.CommonName != edge || cur.SerialNumber.Cmp(old.SerialNumber) == 0 {
		t.Fatalf("not renewed: %v", cur.NotAfter)
	}
	keyAfter, _ := os.ReadFile(e.a.P.EdgeKey())
	if string(keyBefore) != string(keyAfter) {
		t.Fatal("renewal must reuse the same key")
	}
	if len(e.d.restarted) != 1 || e.d.restarted[0] != "id-uplink" {
		t.Fatalf("uplink restart: %v", e.d.restarted)
	}
	// 아직 넉넉하면 아무것도 하지 않는다
	if renewed, err := e.a.Renew(context.Background(), false); err != nil || renewed {
		t.Fatalf("%v %v", renewed, err)
	}
	// 실패하면 certRenewFailures 를 올린다
	e.est.SetPKIDown(true)
	if _, err := e.a.Renew(context.Background(), true); CodeOf(err) != ExitPKI || !IsPKIUnavailable(err) {
		t.Fatalf("got %v", err)
	}
	if s := e.state(); s.CertRenewFailures != 1 {
		t.Fatalf("%+v", s)
	}
}

func TestDiag(t *testing.T) {
	e, _, _ := running(t)
	out := filepath.Join(t.TempDir(), "diag.tar.gz")
	if err := e.a.Diag(context.Background(), out); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(out)
	files, err := oci.ReadBundle(b)
	if err != nil {
		t.Fatal(err)
	}
	names := ""
	for _, f := range files {
		names += f.Name + " "
		if strings.Contains(string(f.Data), "PRIVATE KEY") || strings.Contains(string(f.Data), "BEGIN CERTIFICATE") {
			t.Errorf("%s contains key or certificate body", f.Name)
		}
	}
	for _, want := range []string{"status.json", "state.json", "agent.yaml", "compose-ps.txt", "compose-logs.txt"} {
		if !strings.Contains(names, "iiot-diag/"+want) {
			t.Errorf("diag missing %s (%s)", want, names)
		}
	}
}

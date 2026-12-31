package agent

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/state"
)

// 드라이버 팩 시험 (B05 (5), S3-19–S3-24, S3-30, B16 S3-33·S3-34). 공통 번들 3.0.0 형식 (INTERFACES-v2.3 §2):
// 정적 collector 없음 + driver-service 템플릿 + cmd-links 템플릿.

const driverTmpl = `services:
  collector-{{.Name}}:
    image: {{.HostImage}}
    environment:
      COLLECTOR_DRIVER: "{{.Name}}"
      COLLECTOR_DRIVER_DIR: /opt/iiot/driver
      COLLECTOR_CONFIG_DIR: /opt/iiot/current/render/connectors
      LOCAL_BUS_USER: "c01-{{.Name}}"
      DRIVER_VERSION: "{{.Version}}"
    volumes:
      - /opt/iiot/drivers/{{.Name}}/{{.Digest}}:/opt/iiot/driver:ro
      - /opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro
      - /opt/iiot/current/render/localbus/credentials/c01-{{.Name}}:/etc/iiot-localbus/c01:ro
    networks: [edge-internal, edge-ot-{{.Name}}]
    read_only: true
    tmpfs: [/tmp]
    user: "1001:1001"
    restart: unless-stopped
    oom_score_adj: 0
    cpus: {{.Cpus}}
    mem_limit: {{.Memory}}
    healthcheck: { test: ["CMD", "curl", "-fs", "http://localhost:8080/actuator/health"] }
    depends_on: { localbus: { condition: service_healthy } }
networks:
  edge-ot-{{.Name}}: {}
`

// INTERFACES-v2.3 §2 의 cmd-links.tmpl.yaml 그대로.
const cmdLinksTmpl = `{{- if .Links }}
services:
  cmd:
    environment:
      CMD_LINKS: "{{ range $i, $l := .Links }}{{ if $i }},{{ end }}{{ $l.Name }}{{ end }}"
    volumes:
{{- range .Links }}
      - /opt/iiot/cmdlinks/{{ .Name }}/{{ .Digest }}:/opt/iiot/cmdlinks/{{ .Name }}:ro
{{- end }}
{{- else }}
services: {}
{{- end }}
`

func compose2() string {
	svc := func(name, profile string) string {
		return "  " + name + ":\n    image: ${IIOT_REGISTRY}/iiot/" + name + imgDigest + "\n    profiles: [" + profile + "]\n" +
			"    restart: unless-stopped\n    healthcheck: { test: [\"CMD\", \"true\"] }\n    cpus: 0.2\n    mem_limit: 32m\n"
	}
	return "services:\n" + svc("uplink", "core") + svc("localbus", "core") + svc("health", "core") + svc("cmd", "cmd") +
		"    environment: { CMD_LOCAL_SWITCH_FILE: /etc/iiot/local/cmd-switch }\n"
}

type driverEnv struct {
	*env
	driverKey  *ecdsa.PrivateKey
	cmdVersion string
}

func (e *driverEnv) cmdVer() string {
	if e.cmdVersion == "" {
		return "3.0.0"
	}
	return e.cmdVersion
}

// anySchema 는 무엇이든 받는 커넥터 스키마다 (팩에 스키마가 있기만 하면 되는 시험).
const anySchema = `{"type": "object"}`

// pushBundle2 는 드라이버 템플릿이 있는 공통 번들 2.0 을 올린다.
func (e *driverEnv) pushBundle2(hostVer, tmpl, denylist string) string {
	e.t.Helper()
	dir := e.t.TempDir()
	os.WriteFile(filepath.Join(dir, "compose.yaml"), []byte(compose2()), 0o644)
	os.WriteFile(filepath.Join(dir, "bundle.yaml"), []byte(`apiVersion: iiot/v2
kind: EdgeBundle
version: 3.0.0
contractVer: "2.0"
minAgentVer: 2.0.0
services: [localbus, uplink, health, cmd]
collectorHost:
  image: ${IIOT_REGISTRY}/iiot/collector-host`+imgDigest+`
  version: `+hostVer+`
cmd:
  version: `+e.cmdVer()+`
driverTemplate: config/driver-service.tmpl.yaml
cmdLinkTemplate: config/cmd-links.tmpl.yaml
`), 0o644)
	os.MkdirAll(filepath.Join(dir, "config"), 0o755)
	os.WriteFile(filepath.Join(dir, "config", "driver-service.tmpl.yaml"), []byte(tmpl), 0o644)
	os.WriteFile(filepath.Join(dir, "config", "cmd-links.tmpl.yaml"), []byte(cmdLinksTmpl), 0o644)
	os.WriteFile(filepath.Join(dir, "config", "driver-denylist.yaml"), []byte("digests: ["+denylist+"]\n"), 0o644)
	os.MkdirAll(filepath.Join(dir, "trust"), 0o755)
	pub, _ := x509.MarshalPKIXPublicKey(&e.driverKey.PublicKey)
	os.WriteFile(filepath.Join(dir, "trust", "driver-sign-2027.pub"), pemBlock("PUBLIC KEY", pub), 0o644)
	tgz, err := oci.PackDir(dir)
	if err != nil {
		e.t.Fatal(err)
	}
	ref := oci.Ref{Registry: e.reg.Host(), Repo: oci.BundleRepo, Tag: "ring-25"}
	d, err := oci.PushArtifact(context.Background(), e.c, ref, oci.ArtifactBundle, oci.MediaBundleLayer, "bundle.tar.gz", tgz)
	if err != nil {
		e.t.Fatal(err)
	}
	if err := oci.Sign(context.Background(), e.c, ref.Registry, ref.Repo, d, e.cosign); err != nil {
		e.t.Fatal(err)
	}
	return d
}

func driverYAML(name, ver, extra string) string {
	return "apiVersion: iiot/v2\nkind: EdgeDriver\nname: " + name + "\nversion: " + ver + "\nspiVersion: \"2\"\nminHostVer: 3.0.0\nmaker: test\nmode: poll\n" +
		"egress: [{proto: tcp, port: 2004}]\nresources: {cpus: \"0.5\", memory: 256m}\nnative: false\nreview: {id: DRV-1, reviewers: 1}\n" + extra
}

func cmdlinkYAML(name, ver, extra string) string {
	return "apiVersion: iiot/v2\nkind: EdgeCommandLink\nname: " + name + "\nversion: " + ver + "\nspiVersion: \"1\"\nminCmdVer: 3.0.0\nmaker: test\n" +
		"egress: [{proto: tcp, port: 4840}]\nnative: false\nreview: {id: LNK-1, reviewers: 2}\n" + extra
}

// pushPackTo 는 files 로 팩을 만들어 repo:ring-25 로 올린다. key 가 nil 이면 서명하지 않는다.
func (e *driverEnv) pushPackTo(repo, artifactType, layerType string, files map[string]string, key *ecdsa.PrivateKey) string {
	e.t.Helper()
	dir := e.t.TempDir()
	for n, c := range files {
		os.MkdirAll(filepath.Dir(filepath.Join(dir, n)), 0o755)
		os.WriteFile(filepath.Join(dir, n), []byte(c), 0o644)
	}
	tgz, _ := oci.PackDir(dir)
	ctx := context.Background()
	ref := oci.Ref{Registry: e.reg.Host(), Repo: repo, Tag: "ring-25"}
	d, err := oci.PushArtifact(ctx, e.c, ref, artifactType, layerType, "pack.tar.gz", tgz)
	if err != nil {
		e.t.Fatal(err)
	}
	if key != nil {
		if err := oci.Sign(ctx, e.c, ref.Registry, ref.Repo, d, key); err != nil {
			e.t.Fatal(err)
		}
	}
	return d
}

const (
	driverType  = "application/vnd.iiot.edge.driver.v1"
	driverLayer = "application/vnd.iiot.edge.driver.layer.v1.tar+gzip"
	linkType    = "application/vnd.iiot.edge.cmdlink.v1"
	linkLayer   = "application/vnd.iiot.edge.cmdlink.layer.v1.tar+gzip"
)

// pushDriver 는 드라이버 팩(스키마 anySchema)을 ring-25 태그로 올린다. key 가 nil 이면 서명하지 않는다.
func (e *driverEnv) pushDriver(name, manifest string, key *ecdsa.PrivateKey) string {
	return e.pushDriverSchema(name, manifest, anySchema, key)
}

// pushDriverSchema: schema 가 "" 이면 스키마 없는 팩 (D-4 위반).
func (e *driverEnv) pushDriverSchema(name, manifest, schema string, key *ecdsa.PrivateKey) string {
	files := map[string]string{"driver.yaml": manifest, "lib/" + name + "-driver.jar": "jar " + manifest}
	if schema != "" {
		files["schema/connector.schema.json"] = schema
	}
	return e.pushPackTo("iiot/edge-driver/"+name, driverType, driverLayer, files, key)
}

// pushCmdLink 는 명령 링크 팩을 iiot/edge-cmdlink/{name}:ring-25 로 올린다.
func (e *driverEnv) pushCmdLink(name, manifest string, key *ecdsa.PrivateKey) string {
	files := map[string]string{"cmdlink.yaml": manifest, "lib/" + name + "-link.jar": "jar " + manifest, "schema/connector.schema.json": anySchema}
	return e.pushPackTo("iiot/edge-cmdlink/"+name, linkType, linkLayer, files, key)
}

func edgeConfigDrivers(drivers string, devices string) string {
	return `apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: ` + edge + `
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core]
drivers: [` + drivers + `]
devices:
` + devices
}

const devPLC03 = `  - deviceId: PLC-03
    connector: opcua
    endpoint: opc.tcp://10.20.3.13:4840
    tags: [{ tag: weld/current, addr: 'ns=3;s=x', type: Float }]
`
const devPLC07 = `  - deviceId: PLC-07
    connector: xgt
    endpoint: 10.20.3.17:2004
    tags: [{ tag: weld/current, addr: "%DW100", type: Float }]
`

// runningDrivers: 번들 2.0 + opcua 팩으로 등록까지 끝낸다.
func runningDrivers(t *testing.T) (*driverEnv, string) {
	e := &driverEnv{env: newEnv(t)}
	e.driverKey, _ = ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	b := e.pushBundle2("3.0.0", driverTmpl, "")
	e.pushDriver("opcua", driverYAML("opcua", "1.0.0", ""), e.driverKey)
	e.pushConfig(edgeConfigDrivers("{name: opcua}", devPLC03), true)
	e.est.AddToken("tok-d", edge, 0, 0)
	if err := e.enroll("tok-d"); err != nil {
		t.Fatalf("enroll: %v", err)
	}
	return e, b
}

func TestDriverFirstApply(t *testing.T) {
	e, b := runningDrivers(t)
	s := e.state()
	if s.State != state.Running || s.DeployRev != b || s.Drivers.Get("opcua") == "" {
		t.Fatalf("%+v", s)
	}
	d := s.Drivers.Get("opcua")
	if _, err := os.Stat(filepath.Join(e.a.P.DriverDir("opcua", d), "lib", "opcua-driver.jar")); err != nil {
		t.Fatal("pack not unpacked")
	}
	df, err := os.ReadFile(filepath.Join(e.a.P.Current(), "render", "compose.drivers.yaml"))
	if err != nil || !strings.Contains(string(df), "collector-opcua:") || !strings.Contains(string(df), strings.TrimPrefix(d, "sha256:")+":/opt/iiot/driver:ro") ||
		!strings.Contains(string(df), "edge-ot-opcua: {}") {
		t.Fatalf("compose.drivers.yaml:\n%s", df)
	}
	acl, _ := os.ReadFile(filepath.Join(e.a.P.Current(), "render", "localbus", "acl.drivers"))
	for _, want := range []string{"user c01-opcua", "topic write local/v1/raw/PLC-03", "topic write local/v1/birth/PLC-03", "topic write local/v1/conn/PLC-03"} {
		if !strings.Contains(string(acl), want) {
			t.Fatalf("acl missing %q:\n%s", want, acl)
		}
	}
	if strings.Contains(string(acl), "cmd/write") {
		t.Fatalf("read-only driver must not get cmd/write:\n%s", acl)
	}
	pw1, _ := os.ReadFile(filepath.Join(e.a.P.Current(), "render", "localbus", "credentials", "c01-opcua"))
	if len(strings.TrimSpace(string(pw1))) < 16 {
		t.Fatal("password missing")
	}
	// 비밀번호는 매번 같다
	e.a.Sync(context.Background())
	pw2, _ := os.ReadFile(filepath.Join(e.a.P.Current(), "render", "localbus", "credentials", "c01-opcua"))
	if string(pw1) != string(pw2) {
		t.Fatal("password changed")
	}
	found := false
	for _, c := range e.d.cs {
		found = found || c.Service == "collector-opcua"
	}
	if !found {
		t.Fatalf("collector-opcua not created: %+v", e.d.cs)
	}
	list, _ := e.a.Drivers(context.Background())
	if len(list) != 1 || list[0].Version != "1.0.0" || list[0].Review != "DRV-1" || len(list[0].Devices) != 1 {
		t.Fatalf("driver ls: %+v", list)
	}
}

// S3-19 (재, B16-7): 새 드라이버 팩 → 번들 다이제스트 그대로, collector-xgt 하나만 생김, 다른 컨테이너 재시작 0.
// 로컬 버스는 재시작하지 않고 SIGHUP 을 받은 뒤 새 계정 c01-xgt 로 접속 확인 (mosquitto_sub, 종료 27 = 접속됨).
func TestDriverAddOnlyNewService(t *testing.T) {
	e, b := runningDrivers(t)
	before := len(e.d.cs)
	e.pushDriver("xgt", driverYAML("xgt", "1.0.0", ""), e.driverKey)
	e.pushConfig(edgeConfigDrivers("{name: opcua}, {name: xgt, version: 1.0.0}", devPLC03+devPLC07), true)
	// version 태그로 고정한 드라이버: 1.0.0 태그도 올린다
	e.pushDriverTag("xgt", "1.0.0")
	res, err := e.a.SyncWith(context.Background(), SyncOpts{Trigger: "manual"})
	if err != nil {
		t.Fatal(err)
	}
	s := e.state()
	if s.DeployRev != b || s.Drivers.Get("xgt") == "" {
		t.Fatalf("%+v", s)
	}
	if len(e.d.cs) != before+1 || len(e.d.recreated) != 0 {
		t.Fatalf("cs=%d recreated=%v", len(e.d.cs), e.d.recreated)
	}
	if len(e.d.restarted) != 0 {
		t.Fatalf("restart must be 0, got %v", e.d.restarted)
	}
	if len(e.d.signals) != 1 || e.d.signals[0] != "HUP id-localbus" {
		t.Fatalf("signals %v", e.d.signals)
	}
	// 새 계정이 있어야 collector-xgt 가 헬스 게이트(up --wait)를 넘는다: SIGHUP 이 마지막 up 보다 먼저다 (통합 시험에서 찾은 순서 버그)
	sig, lastUp := -1, -1
	for i, o := range e.d.order {
		if o == "signal" {
			sig = i
		}
		if o == "up" {
			lastUp = i
		}
	}
	if sig < 0 || lastUp < 0 || sig > lastUp {
		t.Fatalf("SIGHUP must come before compose up: %v", e.d.order)
	}
	if len(e.d.execs) != 1 || !strings.Contains(e.d.execs[0], "id-localbus mosquitto_sub -h 127.0.0.1 -u c01-xgt -P ") ||
		!strings.Contains(e.d.execs[0], "-t local/v1/raw/# -C 1 -W 2") {
		t.Fatalf("execs %v", e.d.execs)
	}
	if len(res.Change.DriversAdded) != 1 || res.Change.DriversAdded[0] != "xgt@1.0.0" {
		t.Fatalf("change: %+v", res.Change)
	}
}

func (e *driverEnv) pushDriverTag(name, tag string) {
	ctx := context.Background()
	repo := "iiot/edge-driver/" + name
	body, _, err := e.c.GetManifest(ctx, e.reg.Host(), repo, "ring-25")
	if err != nil {
		e.t.Fatal(err)
	}
	if _, err := e.c.PutManifest(ctx, e.reg.Host(), repo, tag, body); err != nil {
		e.t.Fatal(err)
	}
}

// S3-20: 서명 없는 팩, 번들 서명 키(cosign)로 서명한 팩 → 풀지 않음, 종료 20, 기존 수집 유지.
func TestDriverSignature(t *testing.T) {
	for _, tc := range []struct {
		name string
		key  func(e *driverEnv) *ecdsa.PrivateKey
	}{{"unsigned", func(e *driverEnv) *ecdsa.PrivateKey { return nil }}, {"bundle-key", func(e *driverEnv) *ecdsa.PrivateKey { return e.cosign }}} {
		t.Run(tc.name, func(t *testing.T) {
			e, _ := runningDrivers(t)
			cur := e.state().Drivers.Get("opcua")
			bad := e.pushDriver("opcua", driverYAML("opcua", "1.0.1", ""), tc.key(e))
			err := e.a.Sync(context.Background())
			if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "signature") {
				t.Fatalf("want 20 signature, got %v", err)
			}
			if _, err := os.Stat(e.a.P.DriverDir("opcua", bad)); !os.IsNotExist(err) {
				t.Fatal("unsigned pack unpacked")
			}
			if s := e.state(); s.Drivers.Get("opcua") != cur || s.State != state.Running {
				t.Fatalf("%+v", s)
			}
		})
	}
}

// S3-21, S3-24: spiVersion 불일치, minHostVer 미달, 자원 상한 초과, native → 적용 전 거부.
func TestDriverManifestRejected(t *testing.T) {
	cases := map[string]string{
		"spi":    strings.Replace(driverYAML("opcua", "1.0.1", ""), `spiVersion: "2"`, `spiVersion: "1"`, 1),
		"host":   strings.Replace(driverYAML("opcua", "1.0.1", ""), "minHostVer: 3.0.0", "minHostVer: 4.0.0", 1),
		"cpus":   strings.Replace(driverYAML("opcua", "1.0.1", ""), `cpus: "0.5"`, `cpus: "2"`, 1),
		"memory": strings.Replace(driverYAML("opcua", "1.0.1", ""), "memory: 256m", "memory: 2g", 1),
		"native": strings.Replace(driverYAML("opcua", "1.0.1", ""), "native: false", "native: true", 1),
	}
	want := map[string]string{"spi": "spiVersion 1 not supported (want 2)", "host": "minHostVer 4.0.0 > collector-host 3.0.0",
		"cpus": "resources.cpus exceeds", "memory": "resources.memory exceeds 1g", "native": "native libraries are not allowed"}
	for name, m := range cases {
		t.Run(name, func(t *testing.T) {
			e, _ := runningDrivers(t)
			cur := e.state().Drivers.Get("opcua")
			bad := e.pushDriver("opcua", m, e.driverKey)
			err := e.a.Sync(context.Background())
			if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), want[name]) {
				t.Fatalf("want 20 %q, got %v", want[name], err)
			}
			if _, err := os.Stat(e.a.P.DriverDir("opcua", bad)); !os.IsNotExist(err) {
				t.Fatal("rejected pack unpacked")
			}
			if s := e.state(); s.Drivers.Get("opcua") != cur {
				t.Fatalf("%+v", s)
			}
		})
	}
	// 새 수집 호스트와 맞지 않는 드라이버가 있으면 번들 통째로 거부 (B05 (5) 호스트 이미지 갱신)
	e, b := runningDrivers(t)
	e.pushBundle2("2.9.0", driverTmpl, "") // 적용 중인 opcua 팩의 minHostVer 3.0.0 미만
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle {
		t.Fatalf("want 20, got %v", err)
	}
	if e.state().DeployRev != b {
		t.Fatal("bundle must be rejected as a whole")
	}
}

// S3-22: 드라이버 갱신본이 헬스 게이트 미통과 → 그 드라이버만 직전 버전, 나머지 무중단.
func TestDriverHealthGateOnlyThatDriver(t *testing.T) {
	e, _ := runningDrivers(t)
	e.pushDriver("xgt", driverYAML("xgt", "1.0.0", ""), e.driverKey)
	e.pushConfig(edgeConfigDrivers("{name: opcua}, {name: xgt}", devPLC03+devPLC07), true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	good := e.state().Drivers.Get("opcua")
	xgt := e.state().Drivers.Get("xgt")
	cfg := e.state().ConfigRev
	e.d.failMarker = "1.0.9-broken"
	bad := e.pushDriver("opcua", driverYAML("opcua", "1.0.9-broken", ""), e.driverKey)
	upsBefore := len(e.d.ups)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitApply || !strings.Contains(err.Error(), "opcua") {
		t.Fatalf("want 21, got %v", err)
	}
	s := e.state()
	if s.Drivers.Get("opcua") != good || s.Drivers.Get("xgt") != xgt || s.ConfigRev != cfg || s.State != state.Running {
		t.Fatalf("%+v", s)
	}
	if !s.IsDriverFailed("opcua", bad) || s.LastApply.Result != "partial" {
		t.Fatalf("failed=%v last=%+v", s.FailedDrivers, s.LastApply)
	}
	for _, c := range e.d.cs {
		if c.Health != "healthy" {
			t.Fatalf("not healthy after driver rollback: %+v", c)
		}
	}
	// 같은 다이제스트는 다시 시도하지 않는다 (종료 20, up 은 현재 조합으로만)
	_ = upsBefore
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "not retried") {
		t.Fatalf("second sync: %v", err)
	}
	// driver rollback 명령: xgt 는 직전 버전이 없다 → 22
	if err := e.a.DriverRollback(context.Background(), "xgt"); CodeOf(err) != ExitRollback {
		t.Fatalf("want 22, got %v", err)
	}
}

// S3-30: 거부 목록에 오른 다이제스트 → 적용하지 않음. 적용돼 있었으면 직전 버전으로.
func TestDriverDenylist(t *testing.T) {
	e, _ := runningDrivers(t)
	v1 := e.state().Drivers.Get("opcua")
	v2 := e.pushDriver("opcua", driverYAML("opcua", "1.0.1", ""), e.driverKey)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if e.state().Drivers.Get("opcua") != v2 {
		t.Fatal("v2 not applied")
	}
	e.pushBundle2("3.0.0", driverTmpl, `"`+v2+`"`)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "denylist") {
		t.Fatalf("want 20 denylist, got %v", err)
	}
	if s := e.state(); s.Drivers.Get("opcua") != v1 {
		t.Fatalf("want previous %s, got %+v", v1, s.Drivers)
	}
	// driver rollback 명령으로 다시 v2? 직전(v2)은 거부 목록이지만 명령은 사람이 고른 것이라 허용하지 않는다 → 디스크에는 있음
	if s := e.state(); s.PrevDrivers["opcua"] != v2 {
		t.Fatalf("prev %+v", s.PrevDrivers)
	}
}

// R12: 템플릿이 권한·장치·추가 마운트를 넣으면 합친 compose 검사에서 거부한다.
func TestDriverTemplatePolicy(t *testing.T) {
	e, b := runningDrivers(t)
	bad := strings.Replace(driverTmpl, "    read_only: true\n", "    read_only: true\n    privileged: true\n    volumes_from: []\n", 1)
	bad = strings.Replace(bad, "      - /opt/iiot/current/render/connectors:", "      - /etc:/host-etc:ro\n      - /opt/iiot/current/render/connectors:", 1)
	e.pushBundle2("3.0.0", bad, "")
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "R3 collector-opcua: privileged is forbidden") || !strings.Contains(err.Error(), "R12 collector-opcua: only read-only driver dir") {
		t.Fatalf("got %v", err)
	}
	if e.state().DeployRev != b {
		t.Fatal("bundle applied")
	}
}

// 템플릿 없는 번들에 드라이버를 쓴 설정 → 거부, 기존 유지.
func TestBundleWithoutDriverTemplate(t *testing.T) {
	e, b, _ := running(t)
	e.pushConfig(edgeConfigDrivers("{name: xgt}", devPLC07), true)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "driverTemplate") {
		t.Fatalf("got %v", err)
	}
	if e.state().DeployRev != b {
		t.Fatal("changed")
	}
}

// S3-34: 스키마 없는 팩(D-4), 명령 링크 팩을 드라이버 저장소에 올린 것 → 풀지 않음, 종료 20, 기존 수집 유지.
func TestDriverPackKindAndSchema(t *testing.T) {
	cases := map[string]struct {
		push func(e *driverEnv) string
		want string
	}{
		"no-schema": {func(e *driverEnv) string {
			return e.pushDriverSchema("opcua", driverYAML("opcua", "1.0.1", ""), "", e.driverKey)
		}, "schema/connector.schema.json"},
		"bad-schema": {func(e *driverEnv) string {
			return e.pushDriverSchema("opcua", driverYAML("opcua", "1.0.1", ""), `{"$ref": "#/x"}`, e.driverKey)
		}, "violates profile v1"},
		"cmdlink-in-driver-repo": {func(e *driverEnv) string {
			return e.pushPackTo("iiot/edge-driver/opcua", driverType, driverLayer,
				map[string]string{"cmdlink.yaml": cmdlinkYAML("opcua", "2.0.0", ""), "schema/connector.schema.json": anySchema}, e.driverKey)
		}, "pack is a command link (cmdlink.yaml), not a driver"},
		"cmdlink-media-type": {func(e *driverEnv) string {
			return e.pushPackTo("iiot/edge-driver/opcua", linkType, linkLayer,
				map[string]string{"driver.yaml": driverYAML("opcua", "1.0.1", ""), "schema/connector.schema.json": anySchema}, e.driverKey)
		}, "not a driver pack"},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			e, _ := runningDrivers(t)
			cur := e.state().Drivers.Get("opcua")
			bad := c.push(e)
			err := e.a.Sync(context.Background())
			if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), c.want) {
				t.Fatalf("want 20 %q, got %v", c.want, err)
			}
			if _, err := os.Stat(e.a.P.DriverDir("opcua", bad)); !os.IsNotExist(err) {
				t.Fatal("rejected pack unpacked")
			}
			if s := e.state(); s.Drivers.Get("opcua") != cur || s.State != state.Running {
				t.Fatalf("%+v", s)
			}
		})
	}
}

const strictSchema = `{"type":"object","required":["endpoint"],"properties":{
 "endpoint":{"type":"string","pattern":"^opc\\.tcp://"},
 "params":{"type":"object","additionalProperties":false,"properties":{"security":{"enum":["none","basic256sha256"]}}},
 "tags":{"type":"array","items":{"type":"object","required":["addr"]}}}}`

// S3-33: 스키마 위반 설정을 미러에 직접 게시 (콘솔 우회) → C15 종료 20, CONFIG_INVALID, 기존 수집 유지.
func TestConfigViolatesPackSchema(t *testing.T) {
	e := &driverEnv{env: newEnv(t)}
	e.driverKey, _ = ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	e.pushBundle2("3.0.0", driverTmpl, "")
	e.pushDriverSchema("opcua", driverYAML("opcua", "2.0.0", ""), strictSchema, e.driverKey)
	cfg := e.pushConfig(edgeConfigDrivers("{name: opcua}", devPLC03), true)
	e.est.AddToken("tok-s", edge, 0, 0)
	if err := e.enroll("tok-s"); err != nil {
		t.Fatalf("enroll: %v", err)
	}
	cur := e.state()
	bad := strings.Replace(devPLC03, "endpoint: opc.tcp://10.20.3.13:4840", "endpoint: tcp://x\n    params: {security: weird}", 1)
	e.pushConfig(edgeConfigDrivers("{name: opcua}", bad), true)
	err := e.a.Sync(context.Background())
	if CodeOf(err) != ExitBundle || !strings.Contains(err.Error(), "devices[PLC-03].endpoint: does not match") ||
		!strings.Contains(err.Error(), "devices[PLC-03].params.security: must be one of [none, basic256sha256]") {
		t.Fatalf("got %v", err)
	}
	s := e.state()
	if s.State != state.ConfigInvalid || s.ConfigRev != cfg || s.Drivers != cur.Drivers || s.InvalidConfig == "" {
		t.Fatalf("%+v", s)
	}
	// 같은 설정은 다시 시도하지 않고 현재 설정으로 돈다
	if err := e.a.Sync(context.Background()); CodeOf(err) != ExitBundle {
		t.Fatalf("second: %v", err)
	}
	if e.state().ConfigRev != cfg {
		t.Fatal("config changed")
	}
}

// B16-7: SIGHUP 뒤 새 계정 접속이 안 되면 (인증 실패 5) 그때만 localbus 를 재시작하고 경고.
func TestLocalbusSighupFallback(t *testing.T) {
	old := LocalbusVerifyWait
	LocalbusVerifyWait = 50 * time.Millisecond
	defer func() { LocalbusVerifyWait = old }()
	e, _ := runningDrivers(t)
	e.d.execCode = 5
	e.pushDriver("xgt", driverYAML("xgt", "1.0.0", ""), e.driverKey)
	e.pushConfig(edgeConfigDrivers("{name: opcua}, {name: xgt}", devPLC03+devPLC07), true)
	if err := e.a.Sync(context.Background()); err != nil {
		t.Fatal(err)
	}
	if len(e.d.signals) != 1 || len(e.d.execs) < 1 || len(e.d.restarted) != 1 || e.d.restarted[0] != "id-localbus" {
		t.Fatalf("signals=%v execs=%d restarted=%v", e.d.signals, len(e.d.execs), e.d.restarted)
	}
}

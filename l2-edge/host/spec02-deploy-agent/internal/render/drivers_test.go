package render

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/myiot/iiot-agent/internal/edgeconfig"
)

const tmpl = `services:
  collector-{{.Name}}:
    image: {{.HostImage}}
    environment: { COLLECTOR_DRIVER: "{{.Name}}", COLLECTOR_ALLOW_WRITE: "{{.AllowWrite}}" }
    volumes: ["/opt/iiot/drivers/{{.Name}}/{{.Digest}}:/opt/iiot/driver:ro"]
    cpus: {{.Cpus}}
    mem_limit: {{.Memory}}
networks:
  edge-ot-{{.Name}}: {}
`

func TestDriversCompose(t *testing.T) {
	out, err := DriversCompose([]byte(tmpl), nil)
	if err != nil || string(out) != "services: {}\n" {
		t.Fatalf("%q %v", out, err)
	}
	out, err = DriversCompose([]byte(tmpl), []DriverVars{
		{Name: "xgt", Version: "1.0.0", Digest: "abc", HostImage: "${IIOT_REGISTRY}/iiot/collector-host@sha256:1", Cpus: "0.5", Memory: "512m", AllowWrite: true},
		{Name: "modbus", Version: "1.0.0", Digest: "def", HostImage: "h", Cpus: "0.5", Memory: "512m"},
	})
	if err != nil {
		t.Fatal(err)
	}
	s := string(out)
	for _, want := range []string{"collector-modbus:", "collector-xgt:", "/opt/iiot/drivers/xgt/abc:/opt/iiot/driver:ro", `COLLECTOR_ALLOW_WRITE: "true"`, "edge-ot-xgt: {}", "edge-ot-modbus: {}"} {
		if !strings.Contains(s, want) {
			t.Fatalf("missing %q:\n%s", want, s)
		}
	}
	if strings.Index(s, "collector-modbus") > strings.Index(s, "collector-xgt") {
		t.Fatal("not sorted")
	}
	// 템플릿 밖 서비스·네트워크는 거부한다
	if _, err := DriversCompose([]byte(tmpl+"  evil: {}\n"), []DriverVars{{Name: "xgt"}}); err == nil {
		t.Fatal("extra network must fail")
	}
	if _, err := DriversCompose([]byte("services:\n  other: {}\n"), []DriverVars{{Name: "xgt"}}); err == nil {
		t.Fatal("wrong service name must fail")
	}
}

func TestLocalbus(t *testing.T) {
	c, _ := edgeconfig.Parse([]byte(`devices:
  - {deviceId: PLC-07, connector: xgt}
  - {deviceId: PLC-08, connector: xgt}
  - {deviceId: PLC-03, connector: opcua}
`))
	acl := string(LocalbusACL(c, []DriverACL{{Name: "xgt", AllowWrite: true}, {Name: "opcua"}}))
	xgt := acl[strings.Index(acl, "user c01-xgt"):]
	opc := acl[strings.Index(acl, "user c01-opcua"):strings.Index(acl, "user c01-xgt")]
	if !strings.Contains(xgt, "topic write local/v1/raw/PLC-08") || !strings.Contains(xgt, "topic read local/v1/cmd/write/PLC-07") ||
		!strings.Contains(xgt, "topic read local/v1/cmd/alive") || strings.Contains(xgt, "PLC-03") {
		t.Fatalf("%s", acl)
	}
	if strings.Contains(opc, "cmd/") || !strings.Contains(opc, "topic write local/v1/conn/PLC-03") {
		t.Fatalf("%s", acl)
	}
	dir := t.TempDir()
	ch, err := Localbus(dir, []byte(acl), map[string]string{"xgt": "pw1"})
	if err != nil || !ch {
		t.Fatal(ch, err)
	}
	if ch, _ := Localbus(dir, []byte(acl), map[string]string{"xgt": "pw1"}); ch {
		t.Fatal("unchanged content reported as changed")
	}
	os.WriteFile(filepath.Join(dir, "render", "localbus", "credentials", "c01-old"), []byte("x"), 0o644)
	if ch, _ := Localbus(dir, []byte(acl), map[string]string{"xgt": "pw1"}); !ch {
		t.Fatal("stale credential removal must report change")
	}
	if _, err := os.Stat(filepath.Join(dir, "render", "localbus", "credentials", "c01-old")); !os.IsNotExist(err) {
		t.Fatal("stale credential kept")
	}
}

func TestRenderDetail(t *testing.T) {
	dir := t.TempDir()
	c, _ := edgeconfig.Parse([]byte("brokerUrl: mqtts://x\nprofiles: [core]\ndevices:\n  - {deviceId: A, connector: xgt}\n  - {deviceId: B, connector: opcua, command: {base: x}}\n"))
	ch, err := RenderDetail(dir, Input{Registry: "r", Config: c})
	if err != nil || len(ch) != 2 {
		t.Fatalf("%v %v", ch, err)
	}
	c2, _ := edgeconfig.Parse([]byte("brokerUrl: mqtts://x\nprofiles: [core]\ndevices:\n  - {deviceId: A, connector: modbus}\n"))
	ch, _ = RenderDetail(dir, Input{Registry: "r", Config: c2})
	if len(ch) != 2 || ch[0].DeviceID != "A" || ch[0].OldConnector != "xgt" || ch[0].NewConnector != "modbus" || ch[1].DeviceID != "B" || !ch[1].Command || ch[1].NewConnector != "" {
		t.Fatalf("%+v", ch)
	}
}

func TestUplinkFile(t *testing.T) {
	dir := t.TempDir()
	c, _ := edgeconfig.Parse([]byte("profiles: [core]\n"))
	ch, err := Uplink(dir, c)
	b, _ := os.ReadFile(filepath.Join(dir, "render", "uplink.yaml"))
	if err != nil || !ch || string(b) != "{}\n" {
		t.Fatalf("%q %v", b, err)
	}
	if ch, _ := Uplink(dir, c); ch {
		t.Fatal("unchanged reported as changed")
	}
	c2, _ := edgeconfig.Parse([]byte("uplink:\n  subscribeCmd: false\n  tagGroups:\n    - {name: fast, tier: realtime, alwaysLive: true, tags: [\"weld/*\"]}\n"))
	ch, _ = Uplink(dir, c2)
	b, _ = os.ReadFile(filepath.Join(dir, "render", "uplink.yaml"))
	if !ch || !strings.Contains(string(b), "subscribeCmd: false") || !strings.Contains(string(b), "name: fast") || !strings.Contains(string(b), "weld/*") {
		t.Fatalf("%s", b)
	}
}

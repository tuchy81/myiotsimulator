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
    environment: { COLLECTOR_DRIVER: "{{.Name}}" }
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
		{Name: "xgt", Version: "1.0.0", Digest: "abc", HostImage: "${IIOT_REGISTRY}/iiot/collector-host@sha256:1", Cpus: "0.5", Memory: "512m"},
		{Name: "modbus", Version: "1.0.0", Digest: "def", HostImage: "h", Cpus: "0.5", Memory: "512m"},
	})
	if err != nil {
		t.Fatal(err)
	}
	s := string(out)
	for _, want := range []string{"collector-modbus:", "collector-xgt:", "/opt/iiot/drivers/xgt/abc:/opt/iiot/driver:ro", "edge-ot-xgt: {}", "edge-ot-modbus: {}"} {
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
	acl := string(LocalbusACL(c, []string{"xgt", "opcua"}))
	xgt := acl[strings.Index(acl, "user c01-xgt"):]
	opc := acl[strings.Index(acl, "user c01-opcua"):strings.Index(acl, "user c01-xgt")]
	// INTERFACES-v2.3 §6: 쓰기 줄 없음
	if xgt != "user c01-xgt\ntopic write local/v1/raw/PLC-07\ntopic write local/v1/birth/PLC-07\ntopic write local/v1/conn/PLC-07\n"+
		"topic write local/v1/raw/PLC-08\ntopic write local/v1/birth/PLC-08\ntopic write local/v1/conn/PLC-08\n" || strings.Contains(acl, "cmd/") {
		t.Fatalf("%s", acl)
	}
	if strings.Contains(opc, "cmd/") || !strings.Contains(opc, "topic write local/v1/conn/PLC-03") {
		t.Fatalf("%s", acl)
	}
	dir := t.TempDir()
	base := map[string]string{"c03": "b3", "c04": "b4", "c05": "b5"}
	ch, err := Localbus(dir, []byte(acl), base, map[string]string{"xgt": "pw1"})
	if err != nil || !ch.Changed || len(ch.NewAccounts) != 1 || ch.NewAccounts[0] != "xgt" {
		t.Fatal(ch, err)
	}
	if ch, _ := Localbus(dir, []byte(acl), base, map[string]string{"xgt": "pw1"}); ch.Changed || len(ch.NewAccounts) != 0 {
		t.Fatal("unchanged content reported as changed")
	}
	if ch, _ := Localbus(dir, []byte(acl), base, map[string]string{"xgt": "pw1", "opcua": "pw2"}); !ch.Changed || len(ch.NewAccounts) != 1 || ch.NewAccounts[0] != "opcua" {
		t.Fatal("new account", ch)
	}
	os.WriteFile(filepath.Join(dir, "render", "localbus", "credentials", "c01-old"), []byte("x"), 0o644)
	if ch, _ := Localbus(dir, []byte(acl), base, map[string]string{"xgt": "pw1", "opcua": "pw2"}); !ch.Changed {
		t.Fatal("stale credential removal must report change")
	}
	if _, err := os.Stat(filepath.Join(dir, "render", "localbus", "credentials", "c01-old")); !os.IsNotExist(err) {
		t.Fatal("stale credential kept")
	}
	// 감사 A-02: 기본 계정 c03·c04·c05 도 렌더링한다 (0644, 컨테이너 uid 1001 이 읽는다). 고정 계정 c01 은 만들지 않고, 있으면 지운다
	cd := filepath.Join(dir, "render", "localbus", "credentials")
	for n, pw := range base {
		b, err := os.ReadFile(filepath.Join(cd, n))
		fi, _ := os.Stat(filepath.Join(cd, n))
		if err != nil || string(b) != pw+"\n" || fi.Mode().Perm() != 0o644 {
			t.Fatalf("base credential %s: %q %v", n, b, err)
		}
	}
	os.WriteFile(filepath.Join(cd, "c01"), []byte("fixed"), 0o644)
	if ch, _ := Localbus(dir, []byte(acl), base, map[string]string{"xgt": "pw1", "opcua": "pw2"}); !ch.Changed || len(ch.Rotated) != 0 {
		t.Fatal("fixed c01 removal must report change", ch)
	}
	if _, err := os.Stat(filepath.Join(cd, "c01")); !os.IsNotExist(err) {
		t.Fatal("fixed account c01 kept")
	}
	// 이미 있던 기본 계정 파일의 내용이 바뀌면 Rotated (그 서비스를 재시작해야 한다)
	base["c04"] = "new4"
	if ch, _ := Localbus(dir, []byte(acl), base, map[string]string{"xgt": "pw1", "opcua": "pw2"}); !ch.Changed || len(ch.Rotated) != 1 || ch.Rotated[0] != "c04" {
		t.Fatal("rotated", ch)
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

// INTERFACES-v2.3 §2 의 cmd-links.tmpl.yaml 그대로.
const cmdTmpl = `{{- if .Links }}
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

func TestCmdLinksCompose(t *testing.T) {
	out, err := CmdLinksCompose([]byte(cmdTmpl), nil)
	if err != nil || string(out) != "services: {}\n" {
		t.Fatalf("%q %v", out, err)
	}
	out, err = CmdLinksCompose([]byte(cmdTmpl), []CmdLinkVars{{Name: "opcua", Version: "2.0.0", Digest: "bb"}, {Name: "demo", Digest: "aa"}})
	if err != nil {
		t.Fatal(err)
	}
	s := string(out)
	for _, want := range []string{`CMD_LINKS: "demo,opcua"`, "- /opt/iiot/cmdlinks/demo/aa:/opt/iiot/cmdlinks/demo:ro", "- /opt/iiot/cmdlinks/opcua/bb:/opt/iiot/cmdlinks/opcua:ro"} {
		if !strings.Contains(s, want) {
			t.Fatalf("missing %q:\n%s", want, s)
		}
	}
	if _, err := CmdLinksCompose([]byte("services:\n  uplink: {}\n"), []CmdLinkVars{{Name: "x"}}); err == nil {
		t.Fatal("other service must fail")
	}
}

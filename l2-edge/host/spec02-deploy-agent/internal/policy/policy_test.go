package policy

import (
	"strings"
	"testing"
)

const d = "@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

const good = `
services:
  uplink:
    image: ${IIOT_REGISTRY}/iiot/uplink-agent` + d + `
    restart: unless-stopped
    healthcheck: { test: ["CMD", "true"] }
    cpus: 0.5
    mem_limit: 256m
    devices: ["/dev/tpmrm0:/dev/tpmrm0"]
    environment:
      IIOT_BROKER_URL: ${IIOT_BROKER_URL}
    volumes:
      - /etc/iiot/certs:/certs:ro
  health:
    image: ${IIOT_REGISTRY}/iiot/health` + d + `
    restart: unless-stopped
    healthcheck: { test: ["CMD", "true"] }
    deploy: { resources: { limits: { cpus: "0.25", memory: 128M } } }
    environment:
      - A=1
`

func TestGood(t *testing.T) {
	if v := Check([]byte(good)); len(v) != 0 {
		t.Fatalf("unexpected violations: %v", v)
	}
}

func svc(body string) string {
	return "services:\n  s1:\n" + body
}

const base = `    image: ${IIOT_REGISTRY}/iiot/x` + d + `
    restart: unless-stopped
    healthcheck: { test: ["CMD", "true"] }
    cpus: 0.5
    mem_limit: 64m
`

func TestRules(t *testing.T) {
	cases := []struct{ name, yaml, want string }{
		{"R0 yaml", "services: [", "R0 "},
		{"R0 empty", "services: {}", "R0 no services"},
		{"R1 tag", svc(strings.Replace(base, d, ":1.0", 1)), "R1 s1: image must be"},
		{"R1 foreign registry", svc(strings.Replace(base, "${IIOT_REGISTRY}", "docker.io", 1)), "R1 s1: image must be"},
		{"R1 build", svc(base + "    build: .\n"), "R1 s1: build is forbidden"},
		{"R2 ports", svc(base + "    ports: [\"8080:8080\"]\n"), "R2 s1: ports is forbidden"},
		{"R3 privileged", svc(base + "    privileged: true\n"), "R3 s1: privileged is forbidden"},
		{"R3 nethost", svc(base + "    network_mode: host\n"), "R3 s1: network_mode host is forbidden"},
		{"R3 pidhost", svc(base + "    pid: host\n"), "R3 s1: pid host is forbidden"},
		{"R4 sock short", svc(base + "    volumes: [\"/var/run/docker.sock:/var/run/docker.sock\"]\n"), "R4 s1: docker socket mount is forbidden"},
		{"R4 sock long", svc(base + "    volumes:\n      - { type: bind, source: /run/docker.sock, target: /d.sock }\n"), "R4 s1: docker socket mount is forbidden"},
		{"R5 none", svc(strings.Replace(base, "    healthcheck: { test: [\"CMD\", \"true\"] }\n", "", 1)), "R5 s1: healthcheck required"},
		{"R5 disabled", svc(strings.Replace(base, `test: ["CMD", "true"]`, "disable: true", 1)), "R5 s1: healthcheck required"},
		{"R6", svc(strings.Replace(base, "unless-stopped", "always", 1)), "R6 s1: restart must be unless-stopped"},
		{"R7 cpu", svc(strings.Replace(base, "    cpus: 0.5\n", "", 1)), "R7 s1: cpu and memory limits required"},
		{"R7 mem", svc(strings.Replace(base, "    mem_limit: 64m\n", "", 1)), "R7 s1: cpu and memory limits required"},
		{"R10 other svc", svc(base + "    devices: [\"/dev/tpmrm0\"]\n"), "R10 s1: devices allowed only for uplink /dev/tpmrm0"},
		{"R11 key env", svc(base + "    environment:\n      TLS_PRIVATE_KEY: abc\n"), "R11 s1: key/cert must be a file mount, not env TLS_PRIVATE_KEY"},
		{"R11 list env", svc(base + "    environment:\n      - CLIENT_CERT_PEM=abc\n"), "R11 s1: key/cert must be a file mount, not env CLIENT_CERT_PEM"},
		{"R11 pem value", svc(base + "    environment:\n      FOO: \"-----BEGIN CERTIFICATE-----\"\n"), "R11 s1: PEM content in environment"},
	}
	for _, c := range cases {
		v := Check([]byte(c.yaml))
		found := false
		for _, x := range v {
			if strings.HasPrefix(x, c.want) {
				found = true
			}
		}
		if !found {
			t.Errorf("%s: want %q in %v", c.name, c.want, v)
		}
	}
}

func TestR10OtherDeviceOnUplink(t *testing.T) {
	y := strings.Replace(good, "/dev/tpmrm0:/dev/tpmrm0", "/dev/ttyUSB0", 1)
	v := Check([]byte(y))
	if len(v) != 1 || !strings.HasPrefix(v[0], "R10 uplink") {
		t.Fatalf("%v", v)
	}
}

// R12 (BundlePolicy.checkDriverService 와 같은 문구).
func TestR12DriverService(t *testing.T) {
	good := `services:
  collector-xgt:
    image: ${IIOT_REGISTRY}/iiot/collector-host@sha256:` + strings.Repeat("a", 64) + `
    environment: { COLLECTOR_DRIVER: xgt }
    volumes:
      - /opt/iiot/drivers/xgt/abc:/opt/iiot/driver:ro
      - /opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro
      - /opt/iiot/current/render/localbus/credentials/c01-xgt:/etc/iiot-localbus/c01:ro
    networks: [edge-internal, edge-ot-xgt]
    read_only: true
    user: "1001:1001"
    restart: unless-stopped
    healthcheck: { test: ["CMD", "true"] }
    cpus: 0.5
    mem_limit: 512m
`
	if v := Check([]byte(good)); len(v) != 0 {
		t.Fatalf("%v", v)
	}
	bad := strings.NewReplacer(
		"      - /opt/iiot/drivers/xgt/abc:/opt/iiot/driver:ro", "      - /opt/iiot/drivers/xgt/abc:/opt/iiot/driver\n      - /opt/iiot/drivers/opcua/x:/x:ro",
		"[edge-internal, edge-ot-xgt]", "[edge-internal, edge-ot-xgt, edge-upper]",
		"read_only: true", "read_only: false\n    cap_add: [NET_ADMIN]\n    devices: [/dev/ttyS0]",
		`user: "1001:1001"`, `user: "0:0"`).Replace(good)
	v := strings.Join(Check([]byte(bad)), "\n")
	for _, want := range []string{
		"R12 collector-xgt: only read-only driver dir and connectors mounts allowed (/opt/iiot/drivers/xgt/abc:/opt/iiot/driver)",
		"R12 collector-xgt: only read-only driver dir and connectors mounts allowed (/opt/iiot/drivers/opcua/x:/x:ro)",
		"R12 collector-xgt: network edge-upper not allowed",
		"R12 collector-xgt: read_only: true required",
		"R12 collector-xgt: cap_add forbidden for driver service",
		"R12 collector-xgt: devices forbidden for driver service",
		"R12 collector-xgt: must not run as root",
		"R10 collector-xgt: devices allowed only for uplink /dev/tpmrm0",
	} {
		if !strings.Contains(v, want) {
			t.Errorf("missing %q in\n%s", want, v)
		}
	}
	// 계약 2.0: 이름(collector-opcua)으로 특별 취급하지 않는다 (B16-3). collector-* 는 모두 R12 대상
	legacy := strings.NewReplacer("collector-xgt", "collector-opcua", "    environment: { COLLECTOR_DRIVER: xgt }\n", "", "read_only: true", "read_only: false").Replace(good)
	if v := strings.Join(Check([]byte(legacy)), "\n"); !strings.Contains(v, "R12 collector-opcua: read_only: true required") {
		t.Fatalf("%v", v)
	}
}

// R13 (B16-4): 명령 링크 디렉터리는 cmd 서비스에만, /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro 로만.
func TestR13CmdLinkMounts(t *testing.T) {
	hex := strings.Repeat("b", 64)
	svc := func(name, vols string) string {
		return "  " + name + ":\n    image: ${IIOT_REGISTRY}/iiot/" + name + "@sha256:" + strings.Repeat("a", 64) +
			"\n    restart: unless-stopped\n    healthcheck: { test: [\"CMD\", \"true\"] }\n    cpus: 0.5\n    mem_limit: 512m\n    volumes:\n" + vols
	}
	good := "services:\n" + svc("cmd", "      - /opt/iiot/cmdlinks/opcua/"+hex+":/opt/iiot/cmdlinks/opcua:ro\n")
	if v := Check([]byte(good)); len(v) != 0 {
		t.Fatalf("%v", v)
	}
	bad := "services:\n" + svc("cmd", "      - /opt/iiot/cmdlinks/opcua/"+hex+":/opt/iiot/cmdlinks/opcua\n      - /opt/iiot/cmdlinks/opcua/"+hex+":/opt/iiot/cmdlinks/modbus:ro\n      - /opt/iiot/cmdlinks:/x:ro\n") +
		svc("uplink", "      - /opt/iiot/cmdlinks/opcua/"+hex+":/opt/iiot/cmdlinks/opcua:ro\n")
	v := strings.Join(Check([]byte(bad)), "\n")
	for _, want := range []string{
		"R13 cmd: command link mount must be /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro (/opt/iiot/cmdlinks/opcua/" + hex + ":/opt/iiot/cmdlinks/opcua)",
		"R13 cmd: command link mount must be /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro (/opt/iiot/cmdlinks/opcua/" + hex + ":/opt/iiot/cmdlinks/modbus:ro)",
		"R13 cmd: command link mount must be /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro (/opt/iiot/cmdlinks:/x:ro)",
		"R13 uplink: command link directories may be mounted only into cmd",
	} {
		if !strings.Contains(v, want) {
			t.Errorf("missing %q in\n%s", want, v)
		}
	}
	// 덧씌움 합치기: cmd 의 environment·volumes 만
	base := "services:\n" + svc("cmd", "      - /opt/iiot/current/render:/r:ro\n") + "    environment: { CMD_X: \"1\" }\n"
	ov := "services:\n  cmd:\n    environment:\n      CMD_LINKS: \"opcua\"\n    volumes:\n      - /opt/iiot/cmdlinks/opcua/" + hex + ":/opt/iiot/cmdlinks/opcua:ro\n"
	m, err := MergeCmdOverlay([]byte(base), []byte(ov))
	if err != nil {
		t.Fatal(err)
	}
	if v := Check(m); len(v) != 0 || !strings.Contains(string(m), "CMD_LINKS") || !strings.Contains(string(m), "CMD_X") || !strings.Contains(string(m), "/r:ro") {
		t.Fatalf("%v\n%s", v, m)
	}
	if _, err := MergeCmdOverlay([]byte(base), []byte("services:\n  uplink:\n    volumes: [/a:/b]\n")); err == nil {
		t.Fatal("other service must be refused")
	}
	if _, err := MergeCmdOverlay([]byte(base), []byte("services:\n  cmd:\n    privileged: true\n")); err == nil {
		t.Fatal("other keys must be refused")
	}
	if m, err := MergeCmdOverlay([]byte(base), []byte("services: {}\n")); err != nil || string(m) != base {
		t.Fatal("empty overlay")
	}
}

func TestMerge(t *testing.T) {
	base := "services:\n  uplink: {image: a}\nnetworks:\n  edge-internal: {}\n"
	drv := "services:\n  collector-xgt: {image: b}\nnetworks:\n  edge-ot-xgt: {}\n"
	m, err := Merge([]byte(base), []byte(drv))
	if err != nil {
		t.Fatal(err)
	}
	if names := ServiceNames(m); strings.Join(names, ",") != "uplink,collector-xgt" || !strings.Contains(string(m), "edge-ot-xgt") {
		t.Fatalf("%s", m)
	}
	if _, err := Merge([]byte(base), []byte("services:\n  uplink: {image: evil}\n")); err == nil {
		t.Fatal("duplicate service must fail")
	}
	if _, err := Merge([]byte(base), []byte("services: {}\n")); err != nil {
		t.Fatal(err)
	}
}

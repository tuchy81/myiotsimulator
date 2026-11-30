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

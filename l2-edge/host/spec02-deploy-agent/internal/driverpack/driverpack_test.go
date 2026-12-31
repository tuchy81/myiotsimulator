package driverpack

import (
	"strings"
	"testing"
)

const ok = `apiVersion: iiot/v1
kind: EdgeDriver
name: xgt
version: 1.0.0
spiVersion: "1"
minHostVer: 2.0.0
maker: LS
mode: poll
capabilities: [read]
egress:
  - { proto: tcp, port: 2004 }
resources: { cpus: "0.5", memory: 512m }
native: false
review: { id: DRV-2027-0012, level: read }
`

// DriverManifestValidator (Java) 와 같은 규칙·문구.
func TestValidate(t *testing.T) {
	m, err := Parse([]byte(ok))
	if err != nil {
		t.Fatal(err)
	}
	if e := Validate(m, "xgt", "2.0.0"); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	if m.CPUs() != "0.5" || m.Memory() != "512m" || m.CanWrite() {
		t.Fatal(m)
	}
	cases := []struct{ old, new, want string }{
		{"kind: EdgeDriver", "kind: Driver", "kind must be EdgeDriver"},
		{"name: xgt", "name: XGT", "name invalid: XGT"},
		{"version: 1.0.0", "version: one", "version must be semver: one"},
		{`spiVersion: "1"`, `spiVersion: "2"`, "spiVersion 2 not supported (want 1)"},
		{"minHostVer: 2.0.0", "minHostVer: 2.1.0", "minHostVer 2.1.0 > collector-host 2.0.0"},
		{"mode: poll", "mode: push", "mode must be poll|subscribe"},
		{"capabilities: [read]", "capabilities: [read, exec]", "capabilities must be subset of [read, write]"},
		{"capabilities: [read]", "capabilities: [read, write]", "write capability requires review.level write"},
		{"proto: tcp, port: 2004", "proto: icmp, port: 70000", "egress proto must be tcp|udp"},
		{"proto: tcp, port: 2004", "proto: tcp, port: 70000", "egress port invalid: 70000"},
		{`cpus: "0.5"`, `cpus: "1.5"`, "resources.cpus exceeds 1.0"},
		{`cpus: "0.5"`, `cpus: lots`, "resources.cpus invalid"},
		{"memory: 512m", "memory: 1.5g", "resources.memory exceeds 1g"},
		{"memory: 512m", "memory: big", "resources.memory invalid"},
		{"native: false", "native: true", "native libraries are not allowed"},
	}
	for _, c := range cases {
		m, err := Parse([]byte(strings.Replace(ok, c.old, c.new, 1)))
		if err != nil {
			t.Fatal(err)
		}
		found := false
		for _, e := range Validate(m, "xgt", "2.0.0") {
			found = found || e == c.want
		}
		if !found {
			t.Errorf("%s: want %q in %v", c.new, c.want, Validate(m, "xgt", "2.0.0"))
		}
	}
	m2, _ := Parse([]byte(ok))
	if e := Validate(m2, "opcua", ""); len(e) != 1 || e[0] != "name xgt does not match opcua" {
		t.Fatalf("%v", e)
	}
	if MemoryBytes("1g") != 1<<30 || MemoryBytes("768M") != 768<<20 || MemoryBytes("1024k") != 1<<20 || MemoryBytes("x") != -1 {
		t.Fatal("memoryBytes")
	}
	if CompareSemver("2.0.0", "2.0.0-rc1") != 0 || CompareSemver("1.9.9", "2.0.0") >= 0 || CompareSemver("2.10.0", "2.9.0") <= 0 {
		t.Fatal("semver")
	}
	d, err := ParseDenylist([]byte("digests: [\"sha256:aa\"]\n"))
	if err != nil || !d["sha256:aa"] {
		t.Fatal(d, err)
	}
}

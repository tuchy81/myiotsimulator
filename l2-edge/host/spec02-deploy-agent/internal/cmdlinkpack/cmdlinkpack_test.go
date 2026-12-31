package cmdlinkpack

import (
	"strings"
	"testing"
)

const ok = `apiVersion: iiot/v2
kind: EdgeCommandLink
name: opcua
version: 2.0.0
spiVersion: "1"
minCmdVer: 3.0.0
maker: 플랫폼 개발·운영 조직
egress: [ { proto: tcp, port: 4840 } ]
native: false
review: { id: LNK-2027-0001, reviewers: 2 }
`

// CommandLinkManifestValidator (Java) 와 같은 규칙·문구.
func TestValidate(t *testing.T) {
	m, err := Parse([]byte(ok))
	if err != nil {
		t.Fatal(err)
	}
	if e := Validate(m, "opcua", "3.0.0"); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	cases := []struct{ old, new, want string }{
		{"kind: EdgeCommandLink", "kind: EdgeDriver", "kind must be EdgeCommandLink"},
		{"apiVersion: iiot/v2", "apiVersion: iiot/v1", "apiVersion must be iiot/v2"},
		{`spiVersion: "1"`, `spiVersion: "2"`, "spiVersion 2 not supported (want 1)"},
		{"minCmdVer: 3.0.0", "minCmdVer: 3.1.0", "minCmdVer 3.1.0 > cmd 3.0.0"},
		{"reviewers: 2", "reviewers: 1", "review.reviewers must be >= 2 for a command link"},
		{"native: false", "native: true", "native libraries are not allowed"},
		{"name: opcua", "name: Op", "name invalid: Op"},
	}
	for _, c := range cases {
		m, _ := Parse([]byte(strings.Replace(ok, c.old, c.new, 1)))
		found := false
		for _, e := range Validate(m, "", "3.0.0") {
			found = found || e == c.want
		}
		if !found {
			t.Errorf("%s: want %q in %v", c.new, c.want, Validate(m, "", "3.0.0"))
		}
	}
}

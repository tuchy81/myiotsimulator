package edgeconfig

import (
	"os"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/connschema"
	"github.com/myiot/iiot-agent/internal/testvectors"
)

// B16-1 의 예시 그대로 (계약 2.0).
const Sample = `apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012        # 인증서 CN과 다르면 적용 거부
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, cmd]
journal: { retainHours: 72, replayFactor: 5, rewindSeconds: 10, commitMs: 1000 }
drivers:
  - name: opcua
commandLinks:
  - name: opcua
devices:
  - deviceId: PLC-03
    connector: opcua
    endpoint: opc.tcp://10.20.3.13:4840
    scanIntervalMs: 1000
    params: { security: none }
    tags:
      - { tag: weld/current,    type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."Current"' }
      - { tag: weld/current_sp, type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."CurrentSp"' }
    command:
      link: opcua
      base: 'ns=3;s="DB20"."Cmd"'
      params: {}
      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
`

func TestSampleValid(t *testing.T) {
	if e := Structure([]byte(Sample)); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	c, err := Parse([]byte(Sample))
	if err != nil {
		t.Fatal(err)
	}
	if e := Validate(c, "WELD-EDGE-012", nil); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	if len(c.DeviceNodes) != 1 || c.Devices[0].DeviceID != "PLC-03" || *c.Devices[0].Command.Link != "opcua" {
		t.Fatalf("%+v", c)
	}
	if strings.Join(c.DriverNames(), ",") != "opcua" || strings.Join(c.CommandLinkNames(), ",") != "opcua" || len(c.DevicesOfLink("opcua")) != 1 {
		t.Fatal("names")
	}
}

func TestOtherEdgeRejected(t *testing.T) {
	c, _ := Parse([]byte(Sample))
	e := Validate(c, "WELD-EDGE-013", nil)
	if len(e) != 1 || e[0] != "edgeNodeId WELD-EDGE-012 does not match WELD-EDGE-013" {
		t.Fatalf("%v", e)
	}
}

// S0-22: iiot/v1, 옛 필드, 알 수 없는 필드, conn-* 프로파일은 필드별 사유로 거부한다 (EdgeConfigValidator.structure 문구).
func TestStructure(t *testing.T) {
	v1 := strings.Replace(Sample, "apiVersion: iiot/v2", "apiVersion: iiot/v1", 1)
	if e := Structure([]byte(v1)); len(e) != 1 || !strings.Contains(e[0], "convert it with the migrator") {
		t.Fatalf("%v", e)
	}
	y := strings.Replace(Sample, "addr: 'ns=3;s=\"DB10\".\"Weld\".\"Current\"'", "nodeId: x, colour: red", 1)
	y = strings.Replace(y, "    scanIntervalMs: 1000\n", "    scanIntervalMs: 1000\n    host: 10.0.0.1\n", 1)
	y = strings.Replace(y, "      params: {}\n", "      options: {writeVia: driver}\n", 1)
	y = strings.Replace(y, "  - name: opcua\ncommandLinks", "  - name: opcua\n    allowWrite: true\ncommandLinks", 1)
	y = strings.Replace(y, "profiles: [core, cmd]", "profiles: [core, cmd, conn-modbus]", 1)
	y = strings.Replace(y, "ring: ring-25\n", "ring: ring-25\nfoo: 1\n", 1)
	want := []string{
		"foo: unknown field (driver-specific values go in params)",
		"drivers[opcua].allowWrite: field allowWrite is not allowed in iiot/v2; use commandLinks + command.link",
		"devices[PLC-03].host: field host is not allowed in iiot/v2; use params.host",
		"devices[PLC-03].tags[weld/current].nodeId: field nodeId is not allowed in iiot/v2; use addr",
		"devices[PLC-03].tags[weld/current].colour: unknown field (driver-specific values go in params)",
		"devices[PLC-03].command.options: field options is not allowed in iiot/v2; use command.params",
		"profiles: conn-modbus is not accepted by contract 2.0; use drivers: [{name: modbus}]",
	}
	got := Structure([]byte(y))
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got\n%s\nwant\n%s", strings.Join(got, "\n"), strings.Join(want, "\n"))
	}
	if e := Check([]byte(y), "", nil); !reflect.DeepEqual(e, want) {
		t.Fatalf("check: %v", e)
	}
	if e := Structure([]byte("- a\n")); len(e) != 1 || e[0] != "edge-config must be a YAML mapping" {
		t.Fatalf("%v", e)
	}
}

func TestInvalid(t *testing.T) {
	cases := []struct{ old, new, want string }{
		{"apiVersion: iiot/v2", "apiVersion: v2", "apiVersion must be iiot/v2"},
		{"ring: ring-25", "ring: ring-7", "ring must be one of [ring-5, ring-25, ring-100, ring-cmd]"},
		{"mqtts://mqtt.p03.local:8883", "mqtt://mqtt.p03.local", "brokerUrl must be mqtts://host[:port]"},
		{"profiles: [core, cmd]", "profiles: [cmd]", "profiles must include core"},
		{"profiles: [core, cmd]", "profiles: [core, cmd, foo]", "unknown profile foo"},
		{"profiles: [core, cmd]", "profiles: [core]", "devices[PLC-03]: command requires profile cmd"},
		{"profiles: [core, cmd]", "profiles: [core]", "commandLinks requires profile cmd"},
		{"connector: opcua", "connector: modbus", "devices[PLC-03]: connector modbus is not in drivers"},
		{"      link: opcua\n", "      link: modbus\n", "devices[PLC-03].command: link modbus is not in commandLinks"},
		{"      link: opcua\n", "", "devices[PLC-03].command: link null is not in commandLinks"},
		{"      base: 'ns=3;s=\"DB20\".\"Cmd\"'\n", "", "devices[PLC-03].command: base required"},
		{"deviceId: PLC-03", "deviceId: plc/03", "devices[plc/03]: deviceId invalid"},
		{"scanIntervalMs: 1000", "scanIntervalMs: 10", "devices[PLC-03]: scanIntervalMs must be >= 100"},
		{"tag: weld/current,  ", "tag: Weld/Current,", "devices[PLC-03]: tag name invalid: Weld/Current"},
		{"type: Float, engUnit: A, addr: 'ns=3;s=\"DB10\".\"Weld\".\"Current\"'", "type: Quux, engUnit: A, addr: x", "devices[PLC-03].tags[weld/current]: unknown type Quux"},
		{"min: 80.0, max: 320.0", "min: 400.0, max: 320.0", "devices[PLC-03]: whitelist min/max invalid for weld/current_sp"},
		{"commandCode: 1201, tag: weld/current_sp", "commandCode: 1201, tag: weld/nope", "devices[PLC-03]: whitelist tag not in tags: weld/nope"},
		{"retainHours: 72", "retainHours: 0", "journal values out of range"},
		{"  - name: opcua\ncommandLinks:", "  - name: X-OPC\ncommandLinks:", "drivers: name invalid: X-OPC"},
		{"commandLinks:\n  - name: opcua", "commandLinks:\n  - name: opcua\n    version: latest", "commandLinks[opcua]: version must be semver"},
		{"    command:\n", "    xcommand:\n", "commandLinks declared but no device has a command"},
	}
	for _, cs := range cases {
		y := strings.Replace(Sample, cs.old, cs.new, 1)
		if y == Sample {
			t.Fatalf("replacement %q did not apply", cs.old)
		}
		c, err := Parse([]byte(y))
		if err != nil {
			t.Fatalf("%s: %v", cs.new, err)
		}
		found := false
		errs := Validate(c, "WELD-EDGE-012", nil)
		for _, e := range errs {
			if strings.HasPrefix(e, cs.want) {
				found = true
			}
		}
		if !found {
			t.Errorf("%q: want %q in %v", cs.new, cs.want, errs)
		}
	}
	if _, err := Parse([]byte(strings.Replace(Sample, "scanIntervalMs: 1000", "scanIntervalMs: fast", 1))); err == nil {
		t.Error("type mismatch must fail")
	}
	if _, err := Parse([]byte("")); err == nil {
		t.Error("empty must fail")
	}
}

// B16-3: 프로토콜 이름을 특별 취급하지 않는다. vendor 장치와 아무 이름의 드라이버가 같은 규칙.
func TestNoBuiltinHardcoding(t *testing.T) {
	y := strings.Replace(Sample, "endpoint: opc.tcp://10.20.3.13:4840", "endpoint: http://not-opc", 1)
	c, _ := Parse([]byte(y))
	if e := Validate(c, "", nil); len(e) != 0 {
		t.Fatalf("endpoint format belongs to the pack schema: %v", e)
	}
	v := `apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: PUMP-EDGE-001
groupId: HHI-D01-P03
ring: ring-5
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, vendor-kepware]
devices:
  - deviceId: PUMP-01
    connector: vendor
    tags: [{ tag: pump/flow, type: Float }]
`
	c2, err := Parse([]byte(v))
	if err != nil {
		t.Fatal(err)
	}
	if e := Validate(c2, "", nil); len(e) != 0 {
		t.Fatalf("%v", e)
	}
}

const drvSchema = `{"type":"object","required":["endpoint"],"properties":{
 "endpoint":{"type":"string","pattern":"^opc\\.tcp://"},
 "params":{"type":"object","additionalProperties":false,"properties":{"security":{"enum":["none","basic256sha256"]}}},
 "tags":{"type":"array","items":{"type":"object","required":["addr"]}}}}`
const lnkSchema = `{"type":"object","required":["base"],"additionalProperties":false,"properties":{"endpoint":{"type":"string"},
 "base":{"type":"string","pattern":"^ns="},
 "params":{"type":"object","properties":{"ackTimeoutMs":{"type":"integer","minimum":100}}},
 "deviceParams":{"type":"object","required":["security"]}}}`

func catalog(t *testing.T, withLinkSchema bool) *Catalog {
	ds, err := connschema.Parse([]byte(drvSchema))
	if err != nil {
		t.Fatal(err)
	}
	ls, err := connschema.Parse([]byte(lnkSchema))
	if err != nil {
		t.Fatal(err)
	}
	if !withLinkSchema {
		ls = nil
	}
	return &Catalog{Drivers: map[string]*Pack{"opcua": {Name: "opcua", Version: "2.0.0", Schema: ds}},
		CommandLinks: map[string]*Pack{"opcua": {Name: "opcua", Version: "2.0.0", Schema: ls}}}
}

// B16-2, D-4: 팩 스키마 검사 (C15 가 동기화 때 하는 검사).
func TestCatalogSchema(t *testing.T) {
	c, _ := Parse([]byte(Sample))
	if e := Validate(c, "", catalog(t, true)); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	y := strings.Replace(Sample, "params: { security: none }", "params: { security: weird }", 1)
	y = strings.Replace(y, "endpoint: opc.tcp://10.20.3.13:4840", "endpoint: tcp://x", 1)
	y = strings.Replace(y, "      params: {}\n", "      params: {ackTimeoutMs: 5}\n", 1)
	c2, _ := Parse([]byte(y))
	want := []string{
		"devices[PLC-03].endpoint: does not match ^opc\\.tcp://",
		"devices[PLC-03].params.security: must be one of [none, basic256sha256]",
		"devices[PLC-03].command.params.ackTimeoutMs: less than 100",
	}
	got := Validate(c2, "", catalog(t, true))
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v", got)
	}
	// 링크 스키마는 deviceParams(장치 params 사본)도 본다
	c3, _ := Parse([]byte(strings.Replace(Sample, "params: { security: none }", "params: { mode: x }", 1)))
	if e := Validate(c3, "", catalog(t, true)); len(e) != 2 || e[1] != "devices[PLC-03].command.deviceParams.security: is required" {
		t.Fatalf("%v", e)
	}
	if v := CommandValue(c3.Devices[0]); v["deviceParams"] == nil || v["base"] == nil {
		t.Fatalf("%v", v)
	}
	// 스키마 없는 팩 (D-4), 카탈로그에 없는 팩
	if e := Validate(c, "", catalog(t, false)); len(e) != 1 || e[0] != "commandLinks[opcua]: pack has no schema/connector.schema.json" {
		t.Fatalf("%v", e)
	}
	if e := Validate(c, "", &Catalog{}); len(e) != 2 || e[0] != "drivers[opcua]: not in catalog" {
		t.Fatalf("%v", e)
	}
}

// S0-20: 변환 시험 벡터 test-vectors/migrate (Java EdgeConfigMigrator 와 같은 결과·같은 문제 수).
func TestMigrateVectors(t *testing.T) {
	dir, err := testvectors.Dir()
	if err != nil {
		t.Fatal(err)
	}
	ins, _ := filepath.Glob(filepath.Join(dir, "migrate", "*.in.yaml"))
	if len(ins) == 0 {
		t.Fatalf("no vectors in %s", dir)
	}
	for _, in := range ins {
		base := strings.TrimSuffix(in, ".in.yaml")
		t.Run(filepath.Base(base), func(t *testing.T) {
			src, _ := os.ReadFile(in)
			wantOut, err := os.ReadFile(base + ".out.yaml")
			if err != nil {
				t.Fatal(err)
			}
			pb, _ := os.ReadFile(base + ".problems")
			wantN, err := strconv.Atoi(strings.TrimSpace(string(pb)))
			if err != nil {
				t.Fatal(err)
			}
			r := MigrateV1ToV2(src)
			if len(r.Problems) != wantN || !r.Changed {
				t.Fatalf("problems %d want %d: %v", len(r.Problems), wantN, r.Problems)
			}
			var got, want interface{}
			if err := yaml.Unmarshal(r.YAML, &got); err != nil {
				t.Fatal(err)
			}
			yaml.Unmarshal(wantOut, &want)
			if !reflect.DeepEqual(got, want) {
				t.Fatalf("tree differs\n--- got\n%s\n--- want\n%s", r.YAML, wantOut)
			}
			// 문제 없는 변환 결과는 구조 검사를 통과한다
			if wantN == 0 {
				if e := Check(r.YAML, "", nil); len(e) != 0 {
					t.Fatalf("migrated config invalid: %v", e)
				}
			}
		})
	}
}

func TestMigrateEdgeCases(t *testing.T) {
	if r := MigrateV1ToV2([]byte(Sample)); r.Changed || !r.OK() || string(r.YAML) != Sample {
		t.Fatalf("v2 input must be returned as is: %+v", r)
	}
	if r := MigrateV1ToV2([]byte("apiVersion: x\n")); r.OK() || !strings.Contains(r.Problems[0], "apiVersion must be iiot/v1 to migrate (got x)") {
		t.Fatalf("%+v", r.Problems)
	}
	r := MigrateV1ToV2([]byte("apiVersion: iiot/v1\ndevices:\n  - deviceId: D\n    host: a\n    params: {host: b}\n    colour: red\n    tags: [{tag: t, foo: 1}]\n"))
	if len(r.Problems) != 3 {
		t.Fatalf("%v", r.Problems)
	}
}

package edgeconfig

import (
	"strings"
	"testing"
)

// 스펙 00 §8.2 의 예시 그대로.
const Sample = `apiVersion: iiot/v1
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012        # 인증서 CN과 다르면 적용 거부
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, conn-opcua, cmd]
journal: { retainHours: 72, replayFactor: 5, rewindSeconds: 10, commitMs: 1000 }
devices:
  - deviceId: PLC-03
    connector: opcua
    endpoint: opc.tcp://10.20.3.13:4840
    scanIntervalMs: 1000
    tags:
      - { tag: weld/current,    nodeId: 'ns=3;s="DB10"."Weld"."Current"',   type: Float, engUnit: A }
      - { tag: weld/current_sp, nodeId: 'ns=3;s="DB10"."Weld"."CurrentSp"', type: Float, engUnit: A }
    command:
      base: 'ns=3;s="DB20"."Cmd"'
      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
`

func TestSampleValid(t *testing.T) {
	c, err := Parse([]byte(Sample))
	if err != nil {
		t.Fatal(err)
	}
	if e := Validate(c, "WELD-EDGE-012"); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	if len(c.DeviceNodes) != 1 || c.Devices[0].DeviceID != "PLC-03" {
		t.Fatalf("%+v", c)
	}
}

func TestOtherEdgeRejected(t *testing.T) {
	c, _ := Parse([]byte(Sample))
	e := Validate(c, "WELD-EDGE-013")
	if len(e) != 1 || e[0] != "edgeNodeId WELD-EDGE-012 does not match WELD-EDGE-013" {
		t.Fatalf("%v", e)
	}
}

func TestInvalid(t *testing.T) {
	cases := []struct{ old, new, want string }{
		{"apiVersion: iiot/v1", "apiVersion: v2", "apiVersion must be iiot/v1"},
		{"ring: ring-25", "ring: ring-7", "ring must be one of"},
		{"mqtts://mqtt.p03.local:8883", "mqtt://mqtt.p03.local", "brokerUrl must be mqtts://host[:port]"},
		{"profiles: [core, conn-opcua, cmd]", "profiles: [conn-opcua, cmd]", "profiles must include core"},
		{"profiles: [core, conn-opcua, cmd]", "profiles: [core, conn-opcua, cmd, foo]", "unknown profile foo"},
		{"profiles: [core, conn-opcua, cmd]", "profiles: [core, cmd]", "devices[PLC-03]: connector opcua is not in drivers (or profile conn-opcua)"},
		{"profiles: [core, conn-opcua, cmd]", "profiles: [core, conn-opcua]", "devices[PLC-03]: command requires profile cmd"},
		{"deviceId: PLC-03", "deviceId: plc/03", "devices[plc/03]: deviceId invalid"},
		{"opc.tcp://10.20.3.13:4840", "http://x", "devices[PLC-03]: endpoint must be opc.tcp://…"},
		{"scanIntervalMs: 1000", "scanIntervalMs: 10", "devices[PLC-03]: scanIntervalMs must be >= 100"},
		{"tag: weld/current,  ", "tag: Weld/Current,", "devices[PLC-03]: tag name invalid: Weld/Current"},
		{"type: Float, engUnit: A }\n      - {", "type: Quux, engUnit: A }\n      - {", "devices[PLC-03]/weld/current: unknown type Quux"},
		{"min: 80.0, max: 320.0", "min: 400.0, max: 320.0", "devices[PLC-03]: whitelist min/max invalid for weld/current_sp"},
		{"commandCode: 1201, tag: weld/current_sp", "commandCode: 1201, tag: weld/nope", "devices[PLC-03]: whitelist tag not in tags: weld/nope"},
		{"retainHours: 72", "retainHours: 0", "journal values out of range"},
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
		for _, e := range Validate(c, "WELD-EDGE-012") {
			if strings.HasPrefix(e, cs.want) {
				found = true
			}
		}
		if !found {
			t.Errorf("%q: want %q in %v", cs.new, cs.want, Validate(c, "WELD-EDGE-012"))
		}
	}
	// 타입이 다른 값은 스키마 오류
	if _, err := Parse([]byte(strings.Replace(Sample, "scanIntervalMs: 1000", "scanIntervalMs: fast", 1))); err == nil {
		t.Error("type mismatch must fail")
	}
	if _, err := Parse([]byte("")); err == nil {
		t.Error("empty must fail")
	}
}

// B05 (4): drivers, connector ∈ drivers, conn-{name} N-1, allowWrite 규칙.
func TestDrivers(t *testing.T) {
	y := `apiVersion: iiot/v1
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, cmd, conn-opcua]
drivers:
  - name: xgt
    version: 1.0.0
    allowWrite: false
uplink:
  tagGroups: [{name: fast, tier: realtime, tags: ["weld/*"]}]
devices:
  - deviceId: PLC-03
    connector: opcua
    endpoint: opc.tcp://10.20.3.13:4840
    tags: [{ tag: weld/current, nodeId: x, type: Float }]
  - deviceId: PLC-07
    connector: xgt
    endpoint: 10.20.3.17:2004
    params: {cpu: XGK}
    tags: [{ tag: weld/current, addr: "%DW100", type: Float }]
`
	c, err := Parse([]byte(y))
	if err != nil {
		t.Fatal(err)
	}
	if e := Validate(c, "WELD-EDGE-012"); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	if got := strings.Join(c.EffectiveDrivers(), ","); got != "xgt,opcua" {
		t.Fatalf("effective %s", got)
	}
	if c.Devices[1].Tags[0].Addr == nil || *c.Devices[1].Tags[0].Addr != "%DW100" || c.Devices[1].Params["cpu"] != "XGK" {
		t.Fatalf("addr/params: %+v", c.Devices[1])
	}
	bad := func(old, nw, want string) {
		t.Helper()
		c, err := Parse([]byte(strings.Replace(y, old, nw, 1)))
		if err != nil {
			t.Fatal(err)
		}
		for _, e := range Validate(c, "") {
			if strings.HasPrefix(e, want) {
				return
			}
		}
		t.Errorf("want %q in %v", want, Validate(c, ""))
	}
	bad("connector: xgt", "connector: cimon", "devices[PLC-07]: connector cimon is not in drivers")
	bad("name: xgt", "name: X-GT", "drivers: name invalid: X-GT")
	bad("version: 1.0.0", "version: latest", "drivers[xgt]: version must be semver")
	bad("tier: realtime", "tier: fast", "uplink.tagGroups[fast]: tier must be realtime|deferred")
	bad("params: {cpu: XGK}", "command: {base: x, whitelist: []}", "devices[PLC-07]: command requires drivers[xgt].allowWrite: true")
	// 팩 쪽 검사: write 를 선언하지 않은 팩에 allowWrite
	c2, _ := Parse([]byte(strings.Replace(y, "allowWrite: false", "allowWrite: true", 1)))
	if e := ValidateCatalog(c2, map[string]bool{"xgt": false}); len(e) != 1 || e[0] != "drivers[xgt]: allowWrite requires write capability" {
		t.Fatalf("%v", e)
	}
}

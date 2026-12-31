package render

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/edgeconfig"
)

const sample = `apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, cmd]
journal: { retainHours: 48 }
drivers: [{name: opcua}, {name: modbus}]
devices:
  - deviceId: PLC-03
    connector: opcua
    endpoint: opc.tcp://10.20.3.13:4840
    scanIntervalMs: 1000
    tags:
      - { tag: weld/current, addr: 'ns=3;s="DB10"."Weld"."Current"', type: Float, engUnit: A }
  - deviceId: PLC-04
    connector: modbus
    params: { host: 10.20.3.14, port: 502, unitId: 1 }
    tags:
      - { tag: pump/speed, addr: "100", params: { words: 2 }, type: Float }
`

func in(t *testing.T) Input {
	c, err := edgeconfig.Parse([]byte(sample))
	if err != nil {
		t.Fatal(err)
	}
	return Input{Registry: "harbor.p03.local", ContractVer: "2.0", Config: c}
}

func TestEnvOnlyAllowedKeys(t *testing.T) {
	env := string(Env(in(t)))
	want := "IIOT_REGISTRY=harbor.p03.local\nIIOT_BROKER_URL=mqtts://mqtt.p03.local:8883\nCOMPOSE_PROFILES=core,cmd\n" +
		"IIOT_JOURNAL_RETAIN_HOURS=48\nIIOT_JOURNAL_REPLAY_FACTOR=5\nIIOT_JOURNAL_REWIND_SECONDS=10\nIIOT_JOURNAL_COMMIT_MS=1000\nIIOT_CONTRACT_VER=2.0\n"
	if env != want {
		t.Fatalf("got:\n%s\nwant:\n%s", env, want)
	}
	if strings.Contains(env, "WELD-EDGE-012") || strings.Contains(env, "HHI-D01-P03") {
		t.Fatal(".env must not contain the edge id")
	}
}

func TestRenderConnectorsAndPrune(t *testing.T) {
	dir := t.TempDir()
	i := in(t)
	changed, err := Render(dir, i)
	if err != nil || !changed {
		t.Fatalf("%v changed=%v", err, changed)
	}
	b, err := os.ReadFile(filepath.Join(dir, "render", "connectors", "PLC-03.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(b), "WELD-EDGE-012") || strings.Contains(string(b), "groupId") {
		t.Fatal("connector file must not contain the edge id")
	}
	var d edgeconfig.Device
	if err := yaml.Unmarshal(b, &d); err != nil {
		t.Fatal(err)
	}
	if d.DeviceID != "PLC-03" || d.Connector != "opcua" || *d.Endpoint != "opc.tcp://10.20.3.13:4840" || *d.Tags[0].Addr != `ns=3;s="DB10"."Weld"."Current"` {
		t.Fatalf("%+v", d)
	}
	if _, err := os.Stat(filepath.Join(dir, "render", "connectors", "PLC-04.yaml")); err != nil {
		t.Fatal(err)
	}
	// 다시 렌더링: 바뀐 것 없음
	if changed, _ := Render(dir, i); changed {
		t.Fatal("second render must report no change")
	}
	// 장치가 빠지면 파일도 지운다
	i.Config.Devices = i.Config.Devices[:1]
	i.Config.DeviceNodes = i.Config.DeviceNodes[:1]
	if changed, _ := Render(dir, i); !changed {
		t.Fatal("removal must report change")
	}
	if _, err := os.Stat(filepath.Join(dir, "render", "connectors", "PLC-04.yaml")); !os.IsNotExist(err) {
		t.Fatal("PLC-04.yaml must be removed")
	}
}

func TestSyncTrust(t *testing.T) {
	src, dst := t.TempDir(), t.TempDir()
	os.WriteFile(filepath.Join(src, "cmd-sign-2026q4.pub"), []byte("new"), 0o644)
	os.WriteFile(filepath.Join(src, "cosign.pub"), []byte("evil"), 0o644) // 번들이 검증 키를 바꾸지 못한다
	os.WriteFile(filepath.Join(dst, "cmd-sign-2025q4.pub"), []byte("old"), 0o644)
	os.WriteFile(filepath.Join(dst, "cosign.pub"), []byte("anchor"), 0o644)
	os.WriteFile(filepath.Join(dst, "ca-roots.pem"), []byte("roots"), 0o644)
	if err := SyncTrust(src, dst); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(filepath.Join(dst, "cmd-sign-2026q4.pub")); string(b) != "new" {
		t.Fatal("key not copied")
	}
	if _, err := os.Stat(filepath.Join(dst, "cmd-sign-2025q4.pub")); !os.IsNotExist(err) {
		t.Fatal("stale key not pruned")
	}
	if b, _ := os.ReadFile(filepath.Join(dst, "cosign.pub")); string(b) != "anchor" {
		t.Fatal("cosign.pub must not be touched")
	}
	if _, err := os.Stat(filepath.Join(dst, "ca-roots.pem")); err != nil {
		t.Fatal("ca-roots.pem must stay")
	}
}

package render

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"text/template"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
)

// DriversComposeFile 는 C15 가 만드는 드라이버 서비스 compose 파일이다 (INTERFACES §1.2·1.3). 사람이 고치지 않는다.
const DriversComposeFile = "compose.drivers.yaml"

// DriverVars 는 공통 번들 driver-service.tmpl.yaml 의 템플릿 변수다 (INTERFACES §1.2 표).
type DriverVars struct {
	Name      string // 드라이버 이름 (xgt)
	Version   string // driver.yaml 의 version
	Digest    string // 팩 매니페스트 다이제스트 hex (sha256: 뺀 것)
	HostImage string // bundle.yaml 의 collectorHost.image
	Cpus      string // driver.yaml resources (없으면 "0.5")
	Memory    string // driver.yaml resources (없으면 512m)
}

// DriversCompose 는 드라이버마다 템플릿을 한 번 실행해 나온 YAML 문서(services 1개 + networks 1개)를 합친다.
// 드라이버가 없으면 "services: {}" 다. 템플릿이 다른 이름의 서비스를 만들면 거부한다 (R12: 템플릿 밖 서비스 금지).
func DriversCompose(tmpl []byte, vars []DriverVars) ([]byte, error) {
	if len(vars) == 0 {
		return []byte("services: {}\n"), nil
	}
	t, err := template.New("driver-service").Option("missingkey=error").Parse(string(tmpl))
	if err != nil {
		return nil, fmt.Errorf("driver template: %v", err)
	}
	sort.Slice(vars, func(i, j int) bool { return vars[i].Name < vars[j].Name })
	services := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	networks := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	for _, v := range vars {
		var buf bytes.Buffer
		if err := t.Execute(&buf, v); err != nil {
			return nil, fmt.Errorf("driver template (%s): %v", v.Name, err)
		}
		var doc yaml.Node
		if err := yaml.Unmarshal(buf.Bytes(), &doc); err != nil {
			return nil, fmt.Errorf("driver template output (%s) is not YAML: %v", v.Name, err)
		}
		if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
			return nil, fmt.Errorf("driver template output (%s) is empty", v.Name)
		}
		root := doc.Content[0]
		for i := 0; i+1 < len(root.Content); i += 2 {
			k, val := root.Content[i].Value, root.Content[i+1]
			switch k {
			case "services":
				if val.Kind != yaml.MappingNode || len(val.Content) != 2 || val.Content[0].Value != "collector-"+v.Name {
					return nil, fmt.Errorf("driver template (%s) must produce exactly one service collector-%s", v.Name, v.Name)
				}
				services.Content = append(services.Content, val.Content...)
			case "networks":
				if val.Kind == yaml.MappingNode {
					for j := 0; j+1 < len(val.Content); j += 2 {
						if val.Content[j].Value != "edge-ot-"+v.Name {
							return nil, fmt.Errorf("driver template (%s) may only declare network edge-ot-%s", v.Name, v.Name)
						}
						networks.Content = append(networks.Content, val.Content[j], val.Content[j+1])
					}
				}
			default:
				return nil, fmt.Errorf("driver template (%s): top-level key %s not allowed", v.Name, k)
			}
		}
	}
	root := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map", Content: []*yaml.Node{
		{Kind: yaml.ScalarNode, Value: "services"}, services,
	}}
	if len(networks.Content) > 0 {
		root.Content = append(root.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: "networks"}, networks)
	}
	var out bytes.Buffer
	out.WriteString("# C15 가 만든 파일이다. 고치지 않는다 (B05, INTERFACES §1.2).\n")
	enc := yaml.NewEncoder(&out)
	enc.SetIndent(2)
	if err := enc.Encode(root); err != nil {
		return nil, err
	}
	enc.Close()
	return out.Bytes(), nil
}

// LocalbusACL 은 render/localbus/acl.drivers (Mosquitto ACL) 다 (INTERFACES-v2.3 §6).
// 수집 드라이버는 읽기 전용이다 (계약 2.0): 계정 c01-{name} 은 자기 장치의 raw·birth·conn 발행만 한다. 쓰기 관련 줄은 없다.
func LocalbusACL(c *edgeconfig.EdgeConfig, drivers []string) []byte {
	names := append([]string(nil), drivers...)
	sort.Strings(names)
	var b bytes.Buffer
	b.WriteString("# C15 가 엣지 설정으로 만든 드라이버 계정 ACL (B05, INTERFACES-v2.3 §6). 고치지 않는다.\n")
	for _, n := range names {
		fmt.Fprintf(&b, "\nuser c01-%s\n", n)
		for _, dev := range c.DevicesOf(n) {
			fmt.Fprintf(&b, "topic write local/v1/raw/%s\n", dev.DeviceID)
			fmt.Fprintf(&b, "topic write local/v1/birth/%s\n", dev.DeviceID)
			fmt.Fprintf(&b, "topic write local/v1/conn/%s\n", dev.DeviceID)
		}
	}
	return b.Bytes()
}

// CmdComposeFile 은 C15 가 만드는 명령 링크 덧씌움 compose 파일이다 (B16-4, INTERFACES-v2.3 §2·3). 사람이 고치지 않는다.
const CmdComposeFile = "compose.cmd.yaml"

// CmdLinkVars 는 공통 번들 cmd-links.tmpl.yaml 의 .Links 원소다.
type CmdLinkVars struct {
	Name    string // 링크 이름 (opcua)
	Version string // cmdlink.yaml 의 version
	Digest  string // 팩 매니페스트 다이제스트 hex (sha256: 뺀 것)
}

// CmdLinksCompose 는 템플릿을 .Links 로 한 번 실행한다. 링크가 없으면 템플릿과 상관없이 "services: {}" 다.
// 결과가 YAML 이 아니거나 cmd 서비스 말고 다른 것을 만들면 거부한다 (나머지는 정책 R13 과 MergeCmdOverlay 가 본다).
func CmdLinksCompose(tmpl []byte, links []CmdLinkVars) ([]byte, error) {
	if len(links) == 0 {
		return []byte("services: {}\n"), nil
	}
	t, err := template.New("cmd-links").Option("missingkey=error").Parse(string(tmpl))
	if err != nil {
		return nil, fmt.Errorf("cmd-links template: %v", err)
	}
	sort.Slice(links, func(i, j int) bool { return links[i].Name < links[j].Name })
	var buf bytes.Buffer
	if err := t.Execute(&buf, struct{ Links []CmdLinkVars }{links}); err != nil {
		return nil, fmt.Errorf("cmd-links template: %v", err)
	}
	var top struct {
		Services map[string]interface{} `yaml:"services"`
	}
	var any map[string]interface{}
	if err := yaml.Unmarshal(buf.Bytes(), &any); err != nil {
		return nil, fmt.Errorf("cmd-links template output is not YAML: %v", err)
	}
	for k := range any {
		if k != "services" {
			return nil, fmt.Errorf("cmd-links template: top-level key %s not allowed", k)
		}
	}
	yaml.Unmarshal(buf.Bytes(), &top)
	for n := range top.Services {
		if n != "cmd" {
			return nil, fmt.Errorf("cmd-links template may only change service cmd (got %s)", n)
		}
	}
	out := append([]byte("# C15 가 만든 파일이다. 고치지 않는다 (B16-4, INTERFACES-v2.3 §2).\n"), buf.Bytes()...)
	return out, nil
}

// LocalbusBaseAccounts 는 번들 서비스가 쓰는 로컬 버스 기본 계정이다 (감사 A-02, AUDIT-2026-12-31 §5.1):
// c03 = uplink, c04 = cmd, c05 = health. 고정 계정 c01 은 없다 (수집은 드라이버 계정 c01-{name} 만).
var LocalbusBaseAccounts = []string{"c03", "c04", "c05"}

// LocalbusResult 는 render/localbus 쓰기 결과다. NewAccounts 는 새로 생기거나 비밀번호가 바뀐 드라이버 이름이다
// (SIGHUP 뒤 접속 확인 대상, B16-7). Rotated 는 이미 렌더링돼 있던 기본 계정 파일의 내용이 바뀐 것이다
// (보관소를 잃어 비밀번호를 다시 만든 경우. 파일 하나를 붙인 컨테이너는 옛 내용을 보고 있으므로 그 서비스를 재시작해야 한다).
type LocalbusResult struct {
	Changed     bool
	NewAccounts []string
	Rotated     []string
}

// Localbus 는 releaseDir/render/localbus 를 쓴다: acl.drivers, credentials/{c03,c04,c05}, credentials/c01-{name}.
// base 는 기본 계정 이름 → 비밀번호, passwords 는 드라이버 이름 → 비밀번호다.
// 비밀번호 파일은 컨테이너 사용자(1001)가 읽어야 해서 0644 다 (render 디렉터리는 root 만 쓴다).
// credentials/ 에는 여기서 쓴 파일만 남긴다 (그 밖의 파일은 지운다).
func Localbus(releaseDir string, acl []byte, base, passwords map[string]string) (LocalbusResult, error) {
	var r LocalbusResult
	ld := filepath.Join(releaseDir, "render", "localbus")
	cd := filepath.Join(ld, "credentials")
	if err := os.MkdirAll(cd, 0o755); err != nil {
		return r, err
	}
	write := func(p string, data []byte) (bool, error) {
		if old, err := os.ReadFile(p); err == nil && bytes.Equal(old, data) {
			return false, nil
		}
		r.Changed = true
		return true, config.WriteFileAtomic(p, data, 0o644)
	}
	if _, err := write(filepath.Join(ld, "acl.drivers"), acl); err != nil {
		return r, err
	}
	want := map[string]bool{}
	baseNames := make([]string, 0, len(base))
	for name := range base {
		baseNames = append(baseNames, name)
	}
	sort.Strings(baseNames)
	for _, name := range baseNames {
		want[name] = true
		p := filepath.Join(cd, name)
		_, statErr := os.Stat(p)
		w, err := write(p, []byte(base[name]+"\n"))
		if err != nil {
			return r, err
		}
		if w && statErr == nil {
			r.Rotated = append(r.Rotated, name)
		}
	}
	names := make([]string, 0, len(passwords))
	for name := range passwords {
		names = append(names, name)
	}
	sort.Strings(names)
	for _, name := range names {
		f := "c01-" + name
		want[f] = true
		w, err := write(filepath.Join(cd, f), []byte(passwords[name]+"\n"))
		if err != nil {
			return r, err
		}
		if w {
			r.NewAccounts = append(r.NewAccounts, name)
		}
	}
	entries, _ := os.ReadDir(cd)
	for _, e := range entries {
		if !want[e.Name()] {
			r.Changed = true
			os.RemoveAll(filepath.Join(cd, e.Name()))
		}
	}
	return r, nil
}

// WriteIfChanged 는 내용이 다를 때만 원자적으로 쓴다.
func WriteIfChanged(p string, data []byte) (bool, error) {
	if old, err := os.ReadFile(p); err == nil && bytes.Equal(old, data) {
		return false, nil
	}
	return true, config.WriteFileAtomic(p, data, 0o644)
}

// UplinkFile 은 C03 이 읽는 업링크 설정 파일이다 (UPLINK_SETTINGS_FILE 기본 /opt/iiot/current/render/uplink.yaml).
const UplinkFile = "uplink.yaml"

// Uplink 는 엣지 설정의 uplink 항목(subscribeCmd, tagGroups)을 그대로 render/uplink.yaml 로 쓴다. 없으면 "{}".
// 내용이 바뀌었으면 true (uplink 재시작 대상).
func Uplink(releaseDir string, c *edgeconfig.EdgeConfig) (bool, error) {
	data := []byte("{}\n")
	if c.UplinkNode != nil && len(c.UplinkNode.Content) > 0 {
		var b bytes.Buffer
		enc := yaml.NewEncoder(&b)
		enc.SetIndent(2)
		if err := enc.Encode(c.UplinkNode); err != nil {
			return false, err
		}
		enc.Close()
		data = b.Bytes()
	}
	if err := os.MkdirAll(filepath.Join(releaseDir, "render"), 0o755); err != nil {
		return false, err
	}
	return WriteIfChanged(filepath.Join(releaseDir, "render", UplinkFile), data)
}

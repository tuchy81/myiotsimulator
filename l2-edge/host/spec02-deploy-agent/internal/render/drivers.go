package render

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"text/template"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
)

// DriversComposeFile 는 C15 가 만드는 드라이버 서비스 compose 파일이다 (INTERFACES §1.2·1.3). 사람이 고치지 않는다.
const DriversComposeFile = "compose.drivers.yaml"

// DriverVars 는 공통 번들 driver-service.tmpl.yaml 의 템플릿 변수다 (INTERFACES §1.2 표).
type DriverVars struct {
	Name       string // 드라이버 이름 (xgt)
	Version    string // driver.yaml 의 version
	Digest     string // 팩 매니페스트 다이제스트 hex (sha256: 뺀 것)
	HostImage  string // bundle.yaml 의 collectorHost.image
	Cpus       string // driver.yaml resources (없으면 "0.5")
	Memory     string // driver.yaml resources (없으면 512m)
	AllowWrite bool   // 엣지 설정 allowWrite 이면서 팩이 write 선언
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

// DriverACL 은 로컬 버스 ACL 을 만들 드라이버 하나다.
type DriverACL struct {
	Name       string
	AllowWrite bool
}

// LocalbusACL 은 render/localbus/acl.drivers (Mosquitto ACL) 다 (INTERFACES §1.3).
// 드라이버 계정 c01-{name} 은 자기 장치의 raw·birth·conn 발행만, allowWrite 일 때 cmd/write 구독·cmd/result 발행·cmd/alive 구독.
func LocalbusACL(c *edgeconfig.EdgeConfig, drivers []DriverACL) []byte {
	sort.Slice(drivers, func(i, j int) bool { return drivers[i].Name < drivers[j].Name })
	var b bytes.Buffer
	b.WriteString("# C15 가 엣지 설정으로 만든 드라이버 계정 ACL (B05, INTERFACES §1.3). 고치지 않는다.\n")
	for _, d := range drivers {
		fmt.Fprintf(&b, "\nuser c01-%s\n", d.Name)
		for _, dev := range c.DevicesOf(d.Name) {
			fmt.Fprintf(&b, "topic write local/v1/raw/%s\n", dev.DeviceID)
			fmt.Fprintf(&b, "topic write local/v1/birth/%s\n", dev.DeviceID)
			fmt.Fprintf(&b, "topic write local/v1/conn/%s\n", dev.DeviceID)
			if d.AllowWrite {
				fmt.Fprintf(&b, "topic read local/v1/cmd/write/%s\n", dev.DeviceID)
				fmt.Fprintf(&b, "topic write local/v1/cmd/result/%s\n", dev.DeviceID)
			}
		}
		if d.AllowWrite {
			b.WriteString("topic read local/v1/cmd/alive\n")
		}
	}
	return b.Bytes()
}

// Localbus 는 releaseDir/render/localbus 를 쓴다: acl.drivers, credentials/c01-{name}. 바뀌었으면 changed=true.
// 비밀번호 파일은 컨테이너 사용자(1001)가 읽어야 해서 0644 다 (render 디렉터리는 root 만 쓴다).
func Localbus(releaseDir string, acl []byte, passwords map[string]string) (changed bool, err error) {
	ld := filepath.Join(releaseDir, "render", "localbus")
	cd := filepath.Join(ld, "credentials")
	if err := os.MkdirAll(cd, 0o755); err != nil {
		return false, err
	}
	write := func(p string, data []byte) error {
		if old, err := os.ReadFile(p); err == nil && bytes.Equal(old, data) {
			return nil
		}
		changed = true
		return config.WriteFileAtomic(p, data, 0o644)
	}
	if err := write(filepath.Join(ld, "acl.drivers"), acl); err != nil {
		return changed, err
	}
	want := map[string]bool{}
	for name, pw := range passwords {
		f := "c01-" + name
		want[f] = true
		if err := write(filepath.Join(cd, f), []byte(pw+"\n")); err != nil {
			return changed, err
		}
	}
	entries, _ := os.ReadDir(cd)
	for _, e := range entries {
		if !want[e.Name()] && strings.HasPrefix(e.Name(), "c01-") {
			changed = true
			os.RemoveAll(filepath.Join(cd, e.Name()))
		}
	}
	return changed, nil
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

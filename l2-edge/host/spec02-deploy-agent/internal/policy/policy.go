// Package policy 는 공통 배포 번들 compose.yaml 정책 검사 R1–R13 (스펙 00 §8.1, 아키텍처 §11.4) 이다.
// 계약 라이브러리의 com.myiot.contracts.bundle.BundlePolicy (Java) 와 같은 규칙, 같은 위반 문자열을 쓴다.
package policy

import (
	"fmt"
	"regexp"
	"sort"
	"strings"

	"gopkg.in/yaml.v3"
)

const (
	RegistryVar = "${IIOT_REGISTRY}"
	TPMDevice   = "/dev/tpmrm0"
	TPMService  = "uplink" // R10: devices 를 쓸 수 있는 유일한 서비스
)

var digestRe = regexp.MustCompile(`@sha256:[0-9a-f]{64}$`)

// asText 는 Jackson JsonNode.asText 처럼 스칼라만 문자열로 바꾼다.
func asText(v interface{}) string {
	switch t := v.(type) {
	case nil:
		return ""
	case string:
		return t
	case map[string]interface{}, []interface{}:
		return ""
	default:
		return fmt.Sprint(t)
	}
}

func asBool(v interface{}) bool {
	switch t := v.(type) {
	case bool:
		return t
	case string:
		return strings.TrimSpace(t) == "true"
	case int:
		return t != 0
	}
	return false
}

func asMap(v interface{}) map[string]interface{} {
	m, _ := v.(map[string]interface{})
	return m
}

func asList(v interface{}) []interface{} {
	l, _ := v.([]interface{})
	return l
}

func has(m map[string]interface{}, k string) bool { _, ok := m[k]; return ok }

// Check 는 위반 목록을 돌려준다. 비어 있으면 통과. 형식: "R2 uplink: ports is forbidden".
func Check(composeYAML []byte) []string {
	var doc yaml.Node
	if err := yaml.Unmarshal(composeYAML, &doc); err != nil {
		return []string{"R0 compose.yaml is not valid YAML: " + err.Error()}
	}
	var root map[string]interface{}
	if err := doc.Decode(&root); err != nil {
		return []string{"R0 compose.yaml is not valid YAML: " + err.Error()}
	}
	// 서비스 순서를 원문대로 지키려고 Node 에서 이름을 읽는다.
	names := serviceNames(&doc)
	services := asMap(root["services"])
	if len(services) == 0 {
		return []string{"R0 no services"}
	}
	var v []string
	for _, n := range names {
		s := asMap(services[n])
		if s == nil {
			s = map[string]interface{}{}
		}
		image := asText(s["image"])
		if !strings.HasPrefix(image, RegistryVar+"/") || !digestRe.MatchString(image) {
			v = append(v, "R1 "+n+": image must be "+RegistryVar+"/…@sha256:<digest> ("+image+")")
		}
		if has(s, "build") {
			v = append(v, "R1 "+n+": build is forbidden")
		}
		if has(s, "ports") {
			v = append(v, "R2 "+n+": ports is forbidden")
		}
		if asBool(s["privileged"]) {
			v = append(v, "R3 "+n+": privileged is forbidden")
		}
		if asText(s["network_mode"]) == "host" {
			v = append(v, "R3 "+n+": network_mode host is forbidden")
		}
		if asText(s["pid"]) == "host" {
			v = append(v, "R3 "+n+": pid host is forbidden")
		}
		for _, vol := range asList(s["volumes"]) {
			var src string
			if str, ok := vol.(string); ok {
				src = strings.Split(str, ":")[0]
			} else {
				src = asText(asMap(vol)["source"])
			}
			if strings.Contains(src, "docker.sock") {
				v = append(v, "R4 "+n+": docker socket mount is forbidden")
			}
		}
		if !has(s, "healthcheck") || asBool(asMap(s["healthcheck"])["disable"]) {
			v = append(v, "R5 "+n+": healthcheck required")
		}
		if asText(s["restart"]) != "unless-stopped" {
			v = append(v, "R6 "+n+": restart must be unless-stopped")
		}
		limits := asMap(asMap(asMap(s["deploy"])["resources"])["limits"])
		cpu := has(s, "cpus") || has(limits, "cpus")
		mem := has(s, "mem_limit") || has(limits, "memory")
		if !cpu || !mem {
			v = append(v, "R7 "+n+": cpu and memory limits required")
		}
		if has(s, "devices") {
			for _, d := range asList(s["devices"]) {
				dev := strings.Split(asText(d), ":")[0]
				if n != TPMService || dev != TPMDevice {
					v = append(v, "R10 "+n+": devices allowed only for "+TPMService+" "+TPMDevice)
				}
			}
		}
		var keys []string
		envMap := asMap(s["environment"])
		if envMap != nil {
			keys = mapKeysInOrder(&doc, n)
		} else {
			for _, e := range asList(s["environment"]) {
				keys = append(keys, strings.Split(asText(e), "=")[0])
			}
		}
		for _, k := range keys {
			u := strings.ToUpper(k)
			if strings.Contains(u, "PRIVATE_KEY") || strings.Contains(u, "KEY_PEM") || strings.Contains(u, "CERT_PEM") ||
				strings.Contains(u, "PASSWORD") && strings.Contains(u, "KEYSTORE") {
				v = append(v, "R11 "+n+": key/cert must be a file mount, not env "+k)
			}
		}
		hasDriverEnv := has(envMap, "COLLECTOR_DRIVER")
		for _, e := range asList(s["environment"]) {
			if strings.HasPrefix(asText(e), "COLLECTOR_DRIVER=") {
				hasDriverEnv = true
			}
		}
		if strings.HasPrefix(n, "collector-") || hasDriverEnv {
			v = append(v, CheckDriverService(n, s)...)
		}
		v = append(v, CheckCmdLinkMounts(n, s)...)
		for _, k := range keys {
			if envMap != nil && strings.Contains(asText(envMap[k]), "-----BEGIN") {
				v = append(v, "R11 "+n+": PEM content in environment")
			}
		}
	}
	return v
}

// CheckDriverService 는 R12 다 (B05, BundlePolicy.checkDriverService 와 같은 규칙·문구).
// 드라이버 서비스는 공통 번들 템플릿으로만 만든다. 드라이버 디렉터리·커넥터 설정·자기 로컬 버스 비밀번호만 읽기 전용으로 붙이고,
// 장치·권한·추가 네트워크를 갖지 않는다.
func CheckDriverService(n string, s map[string]interface{}) []string {
	var v []string
	drv := strings.TrimPrefix(n, "collector-")
	if !strings.HasPrefix(n, "collector-") {
		drv = ""
	}
	for _, vol := range asList(s["volumes"]) {
		var spec string
		if str, ok := vol.(string); ok {
			spec = str
		} else {
			m := asMap(vol)
			spec = asText(m["source"]) + ":" + asText(m["target"])
			if asBool(m["read_only"]) {
				spec += ":ro"
			}
		}
		p := strings.Split(spec, ":")
		ro := len(p) >= 3 && strings.Contains(p[2], "ro")
		okSrc := strings.HasPrefix(p[0], "/opt/iiot/drivers/"+drv+"/") || p[0] == "/opt/iiot/current/render/connectors" ||
			p[0] == "./render/connectors" || strings.HasSuffix(p[0], "/render/connectors") ||
			strings.HasSuffix(p[0], "/render/localbus/credentials/c01-"+drv)
		if !okSrc || !ro {
			v = append(v, "R12 "+n+": only read-only driver dir and connectors mounts allowed ("+spec+")")
		}
	}
	if has(s, "devices") {
		v = append(v, "R12 "+n+": devices forbidden for driver service")
	}
	if has(s, "cap_add") {
		v = append(v, "R12 "+n+": cap_add forbidden for driver service")
	}
	if has(s, "security_opt") {
		v = append(v, "R12 "+n+": security_opt forbidden for driver service")
	}
	if !asBool(s["read_only"]) {
		v = append(v, "R12 "+n+": read_only: true required")
	}
	var names []string
	if l := asList(s["networks"]); l != nil {
		for _, x := range l {
			names = append(names, asText(x))
		}
	} else if m := asMap(s["networks"]); m != nil {
		names = append(names, sortedKeys(m)...)
	}
	for _, net := range names {
		if net != "edge-internal" && net != "edge-ot-"+drv && net != "edge-ot" {
			v = append(v, "R12 "+n+": network "+net+" not allowed")
		}
	}
	user := asText(s["user"])
	if user == "root" || user == "0" || strings.HasPrefix(user, "0:") {
		v = append(v, "R12 "+n+": must not run as root")
	}
	return v
}

// CmdService 는 C04 서비스 이름이다 (BundlePolicy.CMD_SERVICE).
const CmdService = "cmd"

var (
	cmdlinkSrcRe = regexp.MustCompile(`^/opt/iiot/cmdlinks/[a-z][a-z0-9]{1,15}/[0-9a-f]{64}$`)
	cmdlinkDstRe = regexp.MustCompile(`^/opt/iiot/cmdlinks/[a-z][a-z0-9]{1,15}$`)
)

// CheckCmdLinkMounts 는 R13 이다 (B16-4, BundlePolicy.checkCmdLinkMounts 와 같은 규칙·문구).
// 명령 링크 디렉터리는 cmd 서비스에만, 읽기 전용으로, /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro 형태로만 붙인다.
func CheckCmdLinkMounts(n string, s map[string]interface{}) []string {
	var v []string
	for _, vol := range asList(s["volumes"]) {
		spec := volumeSpec(vol)
		p := strings.Split(spec, ":")
		touches := strings.HasPrefix(p[0], "/opt/iiot/cmdlinks") || (len(p) > 1 && strings.HasPrefix(p[1], "/opt/iiot/cmdlinks"))
		if !touches {
			continue
		}
		if n != CmdService {
			v = append(v, "R13 "+n+": command link directories may be mounted only into "+CmdService)
			continue
		}
		shape := len(p) >= 3 && cmdlinkSrcRe.MatchString(p[0]) && cmdlinkDstRe.MatchString(p[1]) &&
			strings.HasPrefix(p[0], p[1]+"/") && strings.Contains(p[2], "ro")
		if !shape {
			v = append(v, "R13 "+n+": command link mount must be /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro ("+spec+")")
		}
	}
	return v
}

// volumeSpec 은 짧은 형식은 그대로, 긴 형식은 source:target[:ro] 로 바꾼다 (Java 와 같다).
func volumeSpec(vol interface{}) string {
	if str, ok := vol.(string); ok {
		return str
	}
	m := asMap(vol)
	spec := asText(m["source"]) + ":" + asText(m["target"])
	if asBool(m["read_only"]) {
		spec += ":ro"
	}
	return spec
}

// MergeCmdOverlay 는 render/compose.cmd.yaml 을 합친 compose 위에 겹친다 (docker compose -f … -f compose.cmd.yaml 과 같게).
// 덧씌움은 기존 cmd 서비스의 environment(맵)와 volumes(목록)만 바꿀 수 있다. 다른 서비스·키, 새 서비스는 거부한다.
// overlay 가 "services: {}" 이면 base 그대로다.
func MergeCmdOverlay(base, overlay []byte) ([]byte, error) {
	var ov struct {
		Services map[string]map[string]interface{} `yaml:"services"`
	}
	var top map[string]interface{}
	if err := yaml.Unmarshal(overlay, &top); err != nil {
		return nil, fmt.Errorf("compose.cmd.yaml: %v", err)
	}
	for k := range top {
		if k != "services" {
			return nil, fmt.Errorf("compose.cmd.yaml: top-level key %s not allowed", k)
		}
	}
	if err := yaml.Unmarshal(overlay, &ov); err != nil {
		return nil, fmt.Errorf("compose.cmd.yaml: %v", err)
	}
	if len(ov.Services) == 0 {
		return base, nil
	}
	var doc yaml.Node
	if err := yaml.Unmarshal(base, &doc); err != nil {
		return nil, err
	}
	for name, s := range ov.Services {
		if name != CmdService {
			return nil, fmt.Errorf("compose.cmd.yaml may only change service %s (got %s)", CmdService, name)
		}
		svc := mappingChild(mappingChild(&doc, "services"), name)
		if svc == nil || svc.Kind != yaml.MappingNode {
			return nil, fmt.Errorf("compose.cmd.yaml: service %s is not in the bundle compose.yaml", name)
		}
		for k, val := range s {
			var vn yaml.Node
			if err := vn.Encode(val); err != nil {
				return nil, err
			}
			switch k {
			case "environment":
				if vn.Kind != yaml.MappingNode {
					return nil, fmt.Errorf("compose.cmd.yaml: environment must be a map")
				}
				dst := mappingChild(svc, "environment")
				if dst == nil {
					svc.Content = append(svc.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: "environment"}, &vn)
					continue
				}
				if dst.Kind == yaml.SequenceNode {
					for i := 0; i+1 < len(vn.Content); i += 2 {
						dst.Content = append(dst.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: vn.Content[i].Value + "=" + vn.Content[i+1].Value})
					}
					continue
				}
				for i := 0; i+1 < len(vn.Content); i += 2 {
					if old := mappingChild(dst, vn.Content[i].Value); old != nil {
						*old = *vn.Content[i+1]
					} else {
						dst.Content = append(dst.Content, vn.Content[i], vn.Content[i+1])
					}
				}
			case "volumes":
				if vn.Kind != yaml.SequenceNode {
					return nil, fmt.Errorf("compose.cmd.yaml: volumes must be a list")
				}
				dst := mappingChild(svc, "volumes")
				if dst == nil {
					svc.Content = append(svc.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: "volumes"}, &vn)
				} else {
					dst.Content = append(dst.Content, vn.Content...)
				}
			default:
				return nil, fmt.Errorf("compose.cmd.yaml: key %s not allowed for service %s (only environment, volumes)", k, name)
			}
		}
	}
	return yaml.Marshal(&doc)
}

func sortedKeys(m map[string]interface{}) []string {
	var out []string
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

// Merge 는 compose 파일 여러 개를 `docker compose -f a -f b` 처럼 위에서 아래로 합친다 (최상위 services·networks·volumes 만).
// 같은 서비스 이름이 두 파일에 있으면 오류다: 드라이버 서비스가 번들 서비스를 덮어쓰지 못하게 한다 (R12).
func Merge(files ...[]byte) ([]byte, error) {
	var out *yaml.Node
	for i, f := range files {
		var doc yaml.Node
		if err := yaml.Unmarshal(f, &doc); err != nil {
			return nil, fmt.Errorf("compose file %d: %v", i+1, err)
		}
		if len(doc.Content) == 0 {
			continue
		}
		root := doc.Content[0]
		if root.Kind != yaml.MappingNode {
			return nil, fmt.Errorf("compose file %d: not a mapping", i+1)
		}
		if out == nil {
			out = root
			continue
		}
		for j := 0; j+1 < len(root.Content); j += 2 {
			key, val := root.Content[j], root.Content[j+1]
			dst := mappingChild(out, key.Value)
			if dst == nil || dst.Kind != yaml.MappingNode || val.Kind != yaml.MappingNode {
				if dst == nil {
					out.Content = append(out.Content, key, val)
				}
				continue
			}
			for k := 0; k+1 < len(val.Content); k += 2 {
				if mappingChild(dst, val.Content[k].Value) != nil {
					if key.Value == "services" {
						return nil, fmt.Errorf("service %s is defined twice", val.Content[k].Value)
					}
					continue
				}
				dst.Content = append(dst.Content, val.Content[k], val.Content[k+1])
			}
		}
	}
	if out == nil {
		return []byte("services: {}\n"), nil
	}
	return yaml.Marshal(out)
}

func mappingChild(n *yaml.Node, key string) *yaml.Node {
	if n == nil {
		return nil
	}
	if n.Kind == yaml.DocumentNode && len(n.Content) > 0 {
		n = n.Content[0]
	}
	if n.Kind != yaml.MappingNode {
		return nil
	}
	for i := 0; i+1 < len(n.Content); i += 2 {
		if n.Content[i].Value == key {
			return n.Content[i+1]
		}
	}
	return nil
}

func keysOf(n *yaml.Node) []string {
	var out []string
	if n == nil || n.Kind != yaml.MappingNode {
		return out
	}
	for i := 0; i+1 < len(n.Content); i += 2 {
		out = append(out, n.Content[i].Value)
	}
	return out
}

func serviceNames(doc *yaml.Node) []string { return keysOf(mappingChild(doc, "services")) }

func mapKeysInOrder(doc *yaml.Node, service string) []string {
	return keysOf(mappingChild(mappingChild(mappingChild(doc, "services"), service), "environment"))
}

// ServiceNames 는 compose.yaml 의 서비스 이름을 원문 순서로 돌려준다.
func ServiceNames(composeYAML []byte) []string {
	var doc yaml.Node
	if yaml.Unmarshal(composeYAML, &doc) != nil {
		return nil
	}
	return serviceNames(&doc)
}

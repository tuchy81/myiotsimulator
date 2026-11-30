// Package policy 는 공통 배포 번들 compose.yaml 정책 검사 R1–R11 (스펙 00 §8.1) 이다.
// 계약 라이브러리의 com.myiot.contracts.bundle.BundlePolicy (Java) 와 같은 규칙, 같은 위반 문자열을 쓴다.
package policy

import (
	"fmt"
	"regexp"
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
		for _, k := range keys {
			if envMap != nil && strings.Contains(asText(envMap[k]), "-----BEGIN") {
				v = append(v, "R11 "+n+": PEM content in environment")
			}
		}
	}
	return v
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

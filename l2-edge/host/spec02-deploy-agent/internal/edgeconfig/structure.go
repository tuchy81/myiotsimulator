package edgeconfig

import (
	"strings"

	"gopkg.in/yaml.v3"
)

// 구조 검사 (EdgeConfigValidator.structure 와 같은 규칙·문구·순서).

func keys(xs ...string) map[string]bool {
	m := map[string]bool{}
	for _, x := range xs {
		m[x] = true
	}
	return m
}

var (
	topFields       = keys("apiVersion", "kind", "edgeNodeId", "groupId", "ring", "brokerUrl", "profiles", "journal", "uplink", "drivers", "commandLinks", "devices")
	journalFields   = keys("retainHours", "replayFactor", "rewindSeconds", "commitMs")
	uplinkFields    = keys("subscribeCmd", "tagGroups")
	tagGroupFields  = keys("name", "tier", "alwaysLive", "tags")
	packFields      = keys("name", "version")
	deviceFields    = keys("deviceId", "connector", "endpoint", "scanIntervalMs", "params", "tags", "command")
	tagFields       = keys("tag", "type", "engUnit", "addr", "params")
	commandFields   = keys("link", "base", "params", "whitelist")
	whitelistFields = keys("commandCode", "tag", "min", "max")
	// v1Fields: 1.x 필드 → 2.0 에서 쓸 곳 (오류 문구용).
	v1Fields = map[string]string{
		"nodeId": "addr", "address": "addr", "field": "addr", "words": "params.words",
		"security": "params.security", "host": "params.host", "port": "params.port",
		"unitId": "params.unitId", "brokerUrl": "params.brokerUrl", "topicFilter": "params.topicFilter",
		"devEui": "params.devEui", "expectedIntervalSec": "params.expectedIntervalSec",
		"allowWrite": "commandLinks + command.link", "options": "command.params",
	}
)

// child 는 매핑 노드의 값이다. 없으면 nil.
func child(n *yaml.Node, key string) *yaml.Node {
	if n == nil || n.Kind != yaml.MappingNode {
		return nil
	}
	for i := 0; i+1 < len(n.Content); i += 2 {
		if n.Content[i].Value == key {
			return n.Content[i+1]
		}
	}
	return nil
}

// items 는 시퀀스 노드의 원소다 (시퀀스가 아니면 없음).
func items(n *yaml.Node) []*yaml.Node {
	if n == nil || n.Kind != yaml.SequenceNode {
		return nil
	}
	return n.Content
}

func isNull(n *yaml.Node) bool { return n == nil || (n.Kind == yaml.ScalarNode && n.Tag == "!!null") }

// textOr 는 Jackson asText(def) 처럼: 없거나 null 이면 def, 스칼라면 값, 그 밖이면 "".
func textOr(n *yaml.Node, def string) string {
	if isNull(n) {
		return def
	}
	if n.Kind == yaml.AliasNode && n.Alias != nil {
		n = n.Alias
	}
	if n.Kind == yaml.ScalarNode {
		return n.Value
	}
	return ""
}

// Structure 는 YAML 문법, apiVersion, 알 수 없는 필드, 1.x 필드를 본다. 비어 있으면 통과.
func Structure(data []byte) []string {
	var doc yaml.Node
	if err := yaml.Unmarshal(data, &doc); err != nil {
		return []string{"not valid YAML: " + err.Error()}
	}
	if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
		return []string{"edge-config must be a YAML mapping"}
	}
	root := doc.Content[0]
	if textOr(child(root, "apiVersion"), "") == APIVersionV1 {
		return []string{"apiVersion iiot/v1 is not accepted by contract 2.0; convert it with the migrator (iiot-site edge config migrate)"}
	}
	var e []string
	fields(root, topFields, "", &e)
	fields(child(root, "journal"), journalFields, "journal", &e)
	up := child(root, "uplink")
	fields(up, uplinkFields, "uplink", &e)
	for _, g := range items(child(up, "tagGroups")) {
		fields(g, tagGroupFields, "uplink.tagGroups["+textOr(child(g, "name"), "?")+"]", &e)
	}
	for _, d := range items(child(root, "drivers")) {
		fields(d, packFields, "drivers["+textOr(child(d, "name"), "?")+"]", &e)
	}
	for _, d := range items(child(root, "commandLinks")) {
		fields(d, packFields, "commandLinks["+textOr(child(d, "name"), "?")+"]", &e)
	}
	for _, d := range items(child(root, "devices")) {
		where := "devices[" + textOr(child(d, "deviceId"), "?") + "]"
		fields(d, deviceFields, where, &e)
		for _, t := range items(child(d, "tags")) {
			fields(t, tagFields, where+".tags["+textOr(child(t, "tag"), "?")+"]", &e)
		}
		c := child(d, "command")
		fields(c, commandFields, where+".command", &e)
		for _, w := range items(child(c, "whitelist")) {
			fields(w, whitelistFields, where+".command.whitelist[]", &e)
		}
	}
	for _, p := range items(child(root, "profiles")) {
		s := textOr(p, "")
		if strings.HasPrefix(s, "conn-") {
			e = append(e, "profiles: "+s+" is not accepted by contract 2.0; use drivers: [{name: "+s[5:]+"}]")
		}
	}
	return e
}

func fields(n *yaml.Node, allowed map[string]bool, where string, e *[]string) {
	if n == nil || n.Kind != yaml.MappingNode {
		return
	}
	for i := 0; i+1 < len(n.Content); i += 2 {
		k := n.Content[i].Value
		if allowed[k] {
			continue
		}
		at := k
		if where != "" {
			at = where + "." + k
		}
		if v1, ok := v1Fields[k]; ok {
			*e = append(*e, at+": field "+k+" is not allowed in iiot/v2; use "+v1)
		} else {
			*e = append(*e, at+": unknown field (driver-specific values go in params)")
		}
	}
}

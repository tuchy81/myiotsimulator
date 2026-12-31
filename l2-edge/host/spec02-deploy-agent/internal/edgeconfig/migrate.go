package edgeconfig

import (
	"bytes"
	"reflect"
	"strings"

	"gopkg.in/yaml.v3"
)

// iiot/v1 엣지 설정 → iiot/v2 변환 (B16-1, D-1a 일괄 전환). 계약 EdgeConfigMigrator.v1ToV2 (Java) 와 같은 규칙이고
// 같은 벡터(shared/spec00-contract/schemas/test-vectors/migrate/)를 통과한다. 프로토콜을 모르는 기계적 규칙만 쓴다.
// 사람이 판단해야 하는 경우는 Problems 에 남기고 그 부분은 그대로 둔다.

var (
	// deviceToParams: 장치 수준 1.x 필드 → params 로 옮긴다 (이름 그대로).
	deviceToParams = []string{"security", "host", "port", "unitId", "brokerUrl", "topicFilter", "devEui", "expectedIntervalSec"}
	// tagAddr: 태그 주소로 쓰이던 1.x 필드 (이 순서로 하나만 있어야 한다).
	tagAddr = []string{"nodeId", "address", "field"}
	// linkable: 명령 링크가 있는 connector (변환 때 command.link 기본값). C04 내장 링크였던 것 (변환 규칙 전용).
	linkable     = keys("opcua", "modbus")
	migTagKeys   = keys("tag", "type", "engUnit", "addr", "params", "words", "nodeId", "address", "field")
	migDevKeys   = keys("deviceId", "connector", "endpoint", "scanIntervalMs", "params", "tags", "command")
	migDevParams = keys(deviceToParams...)
)

// MigrateResult 는 변환 결과다. Problems 가 비어 있으면 그대로 써도 된다.
type MigrateResult struct {
	YAML     []byte
	Problems []string
	Changed  bool
}

func (r MigrateResult) OK() bool { return len(r.Problems) == 0 }

// ---- yaml.Node 도우미 ----

func mapping() *yaml.Node { return &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"} }
func sequence() *yaml.Node {
	return &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq", Style: yaml.FlowStyle}
}
func strNode(s string) *yaml.Node { return &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: s} }

func put(m *yaml.Node, k string, v *yaml.Node) {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == k {
			m.Content[i+1] = v
			return
		}
	}
	m.Content = append(m.Content, strNode(k), v)
}

func remove(m *yaml.Node, k string) {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == k {
			m.Content = append(m.Content[:i], m.Content[i+2:]...)
			return
		}
	}
}

func has(m *yaml.Node, k string) bool { return child(m, k) != nil }

func hasNonNull(m *yaml.Node, k string) bool { return !isNull(child(m, k)) }

func deepCopy(n *yaml.Node) *yaml.Node {
	if n == nil {
		return nil
	}
	c := *n
	c.Content = nil
	for _, x := range n.Content {
		c.Content = append(c.Content, deepCopy(x))
	}
	return &c
}

func copyMapping(n *yaml.Node) *yaml.Node {
	if n != nil && n.Kind == yaml.MappingNode {
		c := deepCopy(n)
		c.Style = 0
		return c
	}
	return mapping()
}

func nodeValue(n *yaml.Node) interface{} {
	var v interface{}
	if n != nil {
		_ = n.Decode(&v)
	}
	return v
}

func move(params *yaml.Node, key string, v *yaml.Node, where string, problems *[]string) {
	if old := child(params, key); old != nil && !reflect.DeepEqual(nodeValue(old), nodeValue(v)) {
		*problems = append(*problems, where+": "+key+" and params."+key+" disagree; kept params."+key)
		return
	}
	put(params, key, v)
}

func keysIn(n *yaml.Node) []string {
	var out []string
	if n == nil || n.Kind != yaml.MappingNode {
		return out
	}
	for i := 0; i+1 < len(n.Content); i += 2 {
		out = append(out, n.Content[i].Value)
	}
	return out
}

// MigrateV1ToV2 는 EdgeConfigMigrator.v1ToV2 다.
func MigrateV1ToV2(data []byte) MigrateResult {
	var doc yaml.Node
	if err := yaml.Unmarshal(data, &doc); err != nil {
		return MigrateResult{YAML: data, Problems: []string{"not valid YAML: " + err.Error()}}
	}
	if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
		return MigrateResult{YAML: data, Problems: []string{"edge-config must be a YAML mapping"}}
	}
	root := doc.Content[0]
	api := textOr(child(root, "apiVersion"), "")
	if api == APIVersion {
		return MigrateResult{YAML: data}
	}
	if api != APIVersionV1 {
		return MigrateResult{YAML: data, Problems: []string{"apiVersion must be iiot/v1 to migrate (got " + api + ")"}}
	}
	var problems []string
	out := mapping()
	put(out, "apiVersion", strNode(APIVersion))
	for _, k := range []string{"kind", "edgeNodeId", "groupId", "ring", "brokerUrl"} {
		if v := child(root, k); v != nil {
			put(out, k, v)
		}
	}

	// profiles: conn-{name} → drivers
	var drivers []string
	seenDrv := map[string]bool{}
	addDrv := func(n string) {
		if !seenDrv[n] {
			seenDrv[n] = true
			drivers = append(drivers, n)
		}
	}
	driverVersions := map[string]*yaml.Node{}
	profiles := sequence()
	for _, p := range items(child(root, "profiles")) {
		s := textOr(p, "null")
		if strings.HasPrefix(s, "conn-") {
			addDrv(s[5:])
		} else {
			profiles.Content = append(profiles.Content, strNode(s))
		}
	}
	for _, d := range items(child(root, "drivers")) {
		n := child(d, "name")
		if isNull(n) {
			continue
		}
		name := textOr(n, "")
		addDrv(name)
		if hasNonNull(d, "version") {
			driverVersions[name] = strNode(textOr(child(d, "version"), ""))
		}
	}
	put(out, "profiles", profiles)
	if v := child(root, "journal"); v != nil {
		put(out, "journal", v)
	}
	if v := child(root, "uplink"); v != nil {
		put(out, "uplink", v)
	}
	drvOut := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
	for _, n := range drivers {
		r := mapping()
		r.Style = yaml.FlowStyle
		put(r, "name", strNode(n))
		if v, ok := driverVersions[n]; ok {
			put(r, "version", v)
		}
		drvOut.Content = append(drvOut.Content, r)
	}
	put(out, "drivers", drvOut)

	var links []string
	seenLink := map[string]bool{}
	devOut := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
	for _, d := range items(child(root, "devices")) {
		if d.Kind != yaml.MappingNode {
			continue
		}
		id := textOr(child(d, "deviceId"), "?")
		where := "devices[" + id + "]"
		nd := mapping()
		devOut.Content = append(devOut.Content, nd)
		for _, k := range []string{"deviceId", "connector", "endpoint", "scanIntervalMs"} {
			if v := child(d, k); v != nil {
				put(nd, k, v)
			}
		}
		params := copyMapping(child(d, "params"))
		for _, k := range deviceToParams {
			if hasNonNull(d, k) {
				move(params, k, child(d, k), where, &problems)
			}
		}
		if len(params.Content) > 0 {
			params.Style = yaml.FlowStyle
			put(nd, "params", params)
		}
		tagsOut := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
		put(nd, "tags", tagsOut)
		for _, t := range items(child(d, "tags")) {
			if t.Kind != yaml.MappingNode {
				continue
			}
			tw := where + ".tags[" + textOr(child(t, "tag"), "?") + "]"
			nt := mapping()
			nt.Style = yaml.FlowStyle
			tagsOut.Content = append(tagsOut.Content, nt)
			for _, k := range []string{"tag", "type", "engUnit"} {
				if v := child(t, k); v != nil {
					put(nt, k, v)
				}
			}
			var addrs []string
			if hasNonNull(t, "addr") {
				addrs = append(addrs, textOr(child(t, "addr"), ""))
			}
			for _, k := range tagAddr {
				if hasNonNull(t, k) {
					addrs = append(addrs, textOr(child(t, k), ""))
				}
			}
			distinct := map[string]bool{}
			for _, a := range addrs {
				distinct[a] = true
			}
			if len(distinct) > 1 {
				problems = append(problems, tw+": more than one address field (["+strings.Join(addrs, ", ")+"]); fix by hand")
			}
			if len(addrs) > 0 {
				put(nt, "addr", strNode(addrs[0]))
			}
			tp := copyMapping(child(t, "params"))
			if hasNonNull(t, "words") {
				move(tp, "words", child(t, "words"), tw, &problems)
			}
			if len(tp.Content) > 0 {
				tp.Style = yaml.FlowStyle
				put(nt, "params", tp)
			}
			for _, k := range keysIn(t) {
				if !migTagKeys[k] {
					problems = append(problems, tw+": unknown field "+k+" dropped")
				}
			}
		}
		if c := child(d, "command"); c != nil && c.Kind == yaml.MappingNode {
			nc := mapping()
			put(nd, "command", nc)
			connector := textOr(child(d, "connector"), "")
			link := ""
			if l := child(c, "link"); !isNull(l) {
				link = textOr(l, "")
			} else if linkable[connector] {
				link = connector
			} else {
				problems = append(problems, where+".command: no command link for connector "+connector+"; set command.link by hand")
			}
			if link != "" {
				put(nc, "link", strNode(link))
				if !seenLink[link] {
					seenLink[link] = true
					links = append(links, link)
				}
			}
			if v := child(c, "base"); v != nil {
				put(nc, "base", v)
			}
			cp := mapping()
			for _, src := range []string{"options", "params"} {
				if o := child(c, src); o != nil && o.Kind == yaml.MappingNode {
					for i := 0; i+1 < len(o.Content); i += 2 {
						put(cp, o.Content[i].Value, o.Content[i+1])
					}
				}
			}
			remove(cp, "writeVia")
			if len(cp.Content) > 0 {
				cp.Style = yaml.FlowStyle
				put(nc, "params", cp)
			}
			if v := child(c, "whitelist"); v != nil {
				put(nc, "whitelist", v)
			}
		}
		for _, k := range keysIn(d) {
			if !migDevKeys[k] && !migDevParams[k] {
				problems = append(problems, where+": unknown field "+k+" dropped")
			}
		}
	}
	if len(links) > 0 {
		l := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
		for _, n := range links {
			r := mapping()
			r.Style = yaml.FlowStyle
			put(r, "name", strNode(n))
			l.Content = append(l.Content, r)
		}
		put(out, "commandLinks", l)
	}
	put(out, "devices", devOut)
	var b bytes.Buffer
	enc := yaml.NewEncoder(&b)
	enc.SetIndent(2)
	if err := enc.Encode(out); err != nil {
		return MigrateResult{YAML: data, Problems: []string{err.Error()}}
	}
	enc.Close()
	return MigrateResult{YAML: b.Bytes(), Problems: problems, Changed: true}
}

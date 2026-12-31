// Package edgeconfig 는 엣지 설정 번들의 edge-config.yaml (스펙 00 §8.2) 을 읽고 검증한다.
// 계약 라이브러리의 EdgeConfig / EdgeConfigValidator (Java) 와 같은 키, 같은 규칙이다.
package edgeconfig

import (
	"fmt"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"
)

const (
	APIVersion = "iiot/v1"
	Kind       = "EdgeConfig"
)

var (
	Rings      = []string{"ring-5", "ring-25", "ring-100", "ring-cmd"}
	Profiles   = []string{"core", "cmd", "conn-opcua", "conn-modbus", "conn-lora"}
	connectors = []string{"opcua", "modbus", "lora", "vendor"}
	// BuiltinDrivers: N-1 호환으로 profiles 의 conn-{name} 을 drivers 의 {name} 과 같게 읽는 내장 3종 (BundleSpec.BUILTIN_DRIVERS).
	BuiltinDrivers = []string{"opcua", "modbus", "lora"}
	driverNameRe   = regexp.MustCompile(`^[a-z][a-z0-9]{1,15}$`)
	semverRe       = regexp.MustCompile(`^\d+\.\d+\.\d+([-+][0-9A-Za-z.-]+)?$`)
	tiers          = []string{"realtime", "deferred"}
	nodeIDRe       = regexp.MustCompile(`^[A-Z0-9-]{1,32}$`)
	metricRe       = regexp.MustCompile(`^[a-z0-9_]+(/[a-z0-9_]+)*$`)
	brokerRe       = regexp.MustCompile(`^mqtts://[^:/]+(:\d+)?$`)
	tagTypes       = []string{"BOOLEAN", "INT16", "INT", "DINT", "REAL", "LREAL", "BOOL", "INT32", "INT64", "FLOAT", "DOUBLE", "STRING"}
)

type Journal struct {
	RetainHours   *int `yaml:"retainHours"`
	ReplayFactor  *int `yaml:"replayFactor"`
	RewindSeconds *int `yaml:"rewindSeconds"`
	CommitMs      *int `yaml:"commitMs"`
}

func val(p *int, def int) int {
	if p == nil {
		return def
	}
	return *p
}

// 기본값 72, 5, 10, 1000 (EdgeConfig.Journal.DEFAULT).
func (j *Journal) Retain() int {
	if j == nil {
		return 72
	}
	return val(j.RetainHours, 72)
}
func (j *Journal) Replay() int {
	if j == nil {
		return 5
	}
	return val(j.ReplayFactor, 5)
}
func (j *Journal) Rewind() int {
	if j == nil {
		return 10
	}
	return val(j.RewindSeconds, 10)
}
func (j *Journal) Commit() int {
	if j == nil {
		return 1000
	}
	return val(j.CommitMs, 1000)
}

type Tag struct {
	Tag     string  `yaml:"tag"`
	NodeID  *string `yaml:"nodeId"`
	Address *int    `yaml:"address"`
	Words   *int    `yaml:"words"`
	Field   *string `yaml:"field"`
	Type    *string `yaml:"type"`
	EngUnit *string `yaml:"engUnit"`
	// Addr: jar 드라이버의 주소 표기 (드라이버가 정함, 예 "%DW100"). Params: 드라이버 고유 항목 (계약 1.1).
	Addr   *string                `yaml:"addr"`
	Params map[string]interface{} `yaml:"params"`
}

type Whitelist struct {
	CommandCode *int     `yaml:"commandCode"`
	Tag         *string  `yaml:"tag"`
	Min         *float64 `yaml:"min"`
	Max         *float64 `yaml:"max"`
}

type Command struct {
	Base      *string                `yaml:"base"`
	Whitelist []Whitelist            `yaml:"whitelist"`
	Options   map[string]interface{} `yaml:"options"`
}

type Device struct {
	DeviceID            string   `yaml:"deviceId"`
	Connector           string   `yaml:"connector"`
	Endpoint            *string  `yaml:"endpoint"`
	Security            *string  `yaml:"security"`
	Host                *string  `yaml:"host"`
	Port                *int     `yaml:"port"`
	UnitID              *int     `yaml:"unitId"`
	BrokerURL           *string  `yaml:"brokerUrl"`
	TopicFilter         *string  `yaml:"topicFilter"`
	DevEui              *string  `yaml:"devEui"`
	ExpectedIntervalSec *int     `yaml:"expectedIntervalSec"`
	ScanIntervalMs      *int     `yaml:"scanIntervalMs"`
	Tags                []Tag    `yaml:"tags"`
	Command             *Command `yaml:"command"`
	// Params: 드라이버 고유 항목 (팩의 schema/connector.schema.json 으로 검증, 계약 1.1).
	Params map[string]interface{} `yaml:"params"`
}

// Driver 는 드라이버 팩 참조다 (B05 (4)). Version 이 없으면 엣지의 ring 태그를 따른다.
type Driver struct {
	Name       string  `yaml:"name"`
	Version    *string `yaml:"version"`
	AllowWrite *bool   `yaml:"allowWrite"`
}

func (d Driver) WriteAllowed() bool { return d.AllowWrite != nil && *d.AllowWrite }

// Uplink 는 업링크 설정이다 (B02, B11). 에이전트는 검증만 하고 값은 런타임이 읽는다.
type Uplink struct {
	SubscribeCmd *bool      `yaml:"subscribeCmd"`
	TagGroups    []TagGroup `yaml:"tagGroups"`
}

type TagGroup struct {
	Name       string   `yaml:"name"`
	Tier       *string  `yaml:"tier"`
	AlwaysLive *bool    `yaml:"alwaysLive"`
	Tags       []string `yaml:"tags"`
}

type EdgeConfig struct {
	APIVersion string   `yaml:"apiVersion"`
	Kind       string   `yaml:"kind"`
	EdgeNodeID string   `yaml:"edgeNodeId"`
	GroupID    string   `yaml:"groupId"`
	Ring       string   `yaml:"ring"`
	BrokerURL  string   `yaml:"brokerUrl"`
	Profiles   []string `yaml:"profiles"`
	Journal    *Journal `yaml:"journal"`
	Devices    []Device `yaml:"devices"`
	Drivers    []Driver `yaml:"drivers"`
	Uplink     *Uplink  `yaml:"uplink"`

	// DeviceNodes 는 devices[] 항목의 원문 노드다. 커넥터 파일을 그대로 쓰는 데 쓴다 (스펙 02 §6.4).
	DeviceNodes []*yaml.Node `yaml:"-"`
	// UplinkNode 는 uplink 항목 원문이다. render/uplink.yaml 로 그대로 쓴다 (B02, C03 UPLINK_SETTINGS_FILE).
	UplinkNode *yaml.Node `yaml:"-"`
}

// IsDriverName 은 드라이버 이름 규칙이다 (BundleSpec.DRIVER_NAME_REGEX).
func IsDriverName(s string) bool { return driverNameRe.MatchString(s) }

func IsBuiltinDriver(s string) bool { return in(BuiltinDrivers, s) }

// EffectiveDrivers 는 실제로 켜진 드라이버 이름이다: drivers[] 의 이름 + N-1 호환으로 profiles 의 conn-{name} (EdgeConfig.effectiveDrivers).
func (c *EdgeConfig) EffectiveDrivers() []string {
	var out []string
	seen := map[string]bool{}
	add := func(n string) {
		if n != "" && !seen[n] {
			seen[n] = true
			out = append(out, n)
		}
	}
	for _, d := range c.Drivers {
		add(d.Name)
	}
	for _, p := range c.Profiles {
		if strings.HasPrefix(p, "conn-") {
			add(p[5:])
		}
	}
	return out
}

// Driver 는 drivers[] 에서 이름으로 찾는다. 없으면 nil (conn- 프로파일로만 켠 것 포함).
func (c *EdgeConfig) Driver(name string) *Driver {
	for i := range c.Drivers {
		if c.Drivers[i].Name == name {
			return &c.Drivers[i]
		}
	}
	return nil
}

// DevicesOf 는 그 드라이버를 connector 로 쓰는 장치들이다.
func (c *EdgeConfig) DevicesOf(name string) []Device {
	var out []Device
	for _, d := range c.Devices {
		if d.Connector == name {
			out = append(out, d)
		}
	}
	return out
}

func in(list []string, s string) bool {
	for _, x := range list {
		if x == s {
			return true
		}
	}
	return false
}

// Parse 는 YAML 을 읽는다. 타입이 맞지 않으면 스키마 오류다.
func Parse(data []byte) (*EdgeConfig, error) {
	var doc yaml.Node
	if err := yaml.Unmarshal(data, &doc); err != nil {
		return nil, fmt.Errorf("edge-config.yaml: %w", err)
	}
	if len(doc.Content) == 0 {
		return nil, fmt.Errorf("empty config")
	}
	var c EdgeConfig
	if err := doc.Decode(&c); err != nil {
		return nil, fmt.Errorf("edge-config.yaml: %w", err)
	}
	root := doc.Content[0]
	if root.Kind == yaml.MappingNode {
		for i := 0; i+1 < len(root.Content); i += 2 {
			if root.Content[i].Value == "devices" && root.Content[i+1].Kind == yaml.SequenceNode {
				c.DeviceNodes = root.Content[i+1].Content
			}
			if root.Content[i].Value == "uplink" && root.Content[i+1].Kind == yaml.MappingNode {
				c.UplinkNode = root.Content[i+1]
			}
		}
	}
	return &c, nil
}

func nodeID(s string) bool { return nodeIDRe.MatchString(s) }
func metricName(s string) bool {
	return len(s) <= 128 && metricRe.MatchString(s)
}
func str(p *string) string {
	if p == nil {
		return "null"
	}
	return *p
}
func blank(p *string) bool { return p == nil || strings.TrimSpace(*p) == "" }

// Validate 는 오류 목록을 돌려준다. 비어 있으면 통과.
// expectedEdgeNodeID 가 비어 있지 않으면 설정의 edgeNodeId 와 같아야 한다 (인증서 CN).
func Validate(c *EdgeConfig, expectedEdgeNodeID string) []string {
	if c == nil {
		return []string{"empty config"}
	}
	var e []string
	add := func(f string, a ...interface{}) { e = append(e, fmt.Sprintf(f, a...)) }
	if c.APIVersion != APIVersion {
		add("apiVersion must be %s", APIVersion)
	}
	if c.Kind != Kind {
		add("kind must be %s", Kind)
	}
	if !nodeID(c.EdgeNodeID) {
		add("edgeNodeId invalid: %s", c.EdgeNodeID)
	} else if expectedEdgeNodeID != "" && expectedEdgeNodeID != c.EdgeNodeID {
		add("edgeNodeId %s does not match %s", c.EdgeNodeID, expectedEdgeNodeID)
	}
	if !nodeID(c.GroupID) {
		add("groupId invalid: %s", c.GroupID)
	}
	if !in(Rings, c.Ring) {
		add("ring must be one of %v", Rings)
	}
	if !brokerRe.MatchString(c.BrokerURL) {
		add("brokerUrl must be mqtts://host[:port]")
	}
	if !in(c.Profiles, "core") {
		add("profiles must include core")
	} else {
		for _, p := range c.Profiles {
			if !in(Profiles, p) && !strings.HasPrefix(p, "vendor-") && !(strings.HasPrefix(p, "conn-") && IsDriverName(p[5:])) {
				add("unknown profile %s", p)
			}
		}
	}
	driverNames := map[string]bool{}
	for _, d := range c.Drivers {
		if !IsDriverName(d.Name) {
			add("drivers: name invalid: %s", d.Name)
			continue
		}
		if driverNames[d.Name] {
			add("drivers: duplicate %s", d.Name)
		}
		driverNames[d.Name] = true
		if d.Version != nil && !semverRe.MatchString(*d.Version) {
			add("drivers[%s]: version must be semver", d.Name)
		}
	}
	enabled := map[string]bool{}
	for _, n := range c.EffectiveDrivers() {
		enabled[n] = true
	}
	if c.Uplink != nil {
		for _, g := range c.Uplink.TagGroups {
			if strings.TrimSpace(g.Name) == "" {
				add("uplink.tagGroups: name required")
			}
			if g.Tier != nil && !in(tiers, *g.Tier) {
				add("uplink.tagGroups[%s]: tier must be realtime|deferred", g.Name)
			}
		}
	}
	if c.Journal != nil {
		j := c.Journal
		if j.Retain() < 1 || j.Replay() < 1 || j.Rewind() < 0 || j.Commit() < 100 {
			add("journal values out of range")
		}
	}
	devices := map[string]bool{}
	for _, d := range c.Devices {
		where := "devices[" + d.DeviceID + "]"
		if !nodeID(d.DeviceID) {
			add("%s: deviceId invalid", where)
			continue
		}
		if devices[d.DeviceID] {
			add("%s: duplicate deviceId", where)
		}
		devices[d.DeviceID] = true
		if !in(connectors, d.Connector) && !IsDriverName(d.Connector) {
			add("%s: unknown connector %s", where, d.Connector)
			continue
		}
		// connector 는 drivers[] (또는 N-1 의 conn-{name} 프로파일) 중 하나여야 한다 (B05 (4) MUST)
		if d.Connector != "vendor" && !enabled[d.Connector] {
			add("%s: connector %s is not in drivers (or profile conn-%s)", where, d.Connector, d.Connector)
		}
		jarDriver := !in(connectors, d.Connector)
		if d.Connector == "opcua" && (d.Endpoint == nil || !strings.HasPrefix(*d.Endpoint, "opc.tcp://")) {
			add("%s: endpoint must be opc.tcp://…", where)
		}
		if d.Connector == "modbus" && d.Host == nil && d.Endpoint == nil {
			add("%s: host required", where)
		}
		if d.Connector == "lora" && (d.BrokerURL == nil || d.TopicFilter == nil) {
			add("%s: brokerUrl and topicFilter required", where)
		}
		if d.ScanIntervalMs != nil && *d.ScanIntervalMs < 100 {
			add("%s: scanIntervalMs must be >= 100", where)
		}
		tags := map[string]bool{}
		if len(d.Tags) == 0 {
			add("%s: tags required", where)
		}
		for _, t := range d.Tags {
			if !metricName(t.Tag) {
				add("%s: tag name invalid: %s", where, t.Tag)
				continue
			}
			if tags[t.Tag] {
				add("%s: duplicate tag %s", where, t.Tag)
			}
			tags[t.Tag] = true
			if t.Type == nil || !in(tagTypes, strings.ToUpper(strings.TrimSpace(*t.Type))) {
				add("%s/%s: unknown type %s", where, t.Tag, str(t.Type))
			}
			if d.Connector == "opcua" && blank(t.NodeID) {
				add("%s/%s: nodeId required", where, t.Tag)
			}
			if d.Connector == "modbus" && t.Address == nil {
				add("%s/%s: address required", where, t.Tag)
			}
		}
		if d.Command != nil {
			if c.Profiles != nil && !in(c.Profiles, "cmd") {
				add("%s: command requires profile cmd", where)
			}
			if jarDriver {
				if drv := c.Driver(d.Connector); drv == nil || !drv.WriteAllowed() {
					add("%s: command requires drivers[%s].allowWrite: true", where, d.Connector)
				}
			}
			if blank(d.Command.Base) {
				add("%s: command.base required", where)
			}
			for _, w := range d.Command.Whitelist {
				if w.CommandCode == nil || *w.CommandCode < 1 || *w.CommandCode > 65535 {
					add("%s: whitelist commandCode invalid", where)
				}
				if w.Tag == nil || !tags[*w.Tag] {
					add("%s: whitelist tag not in tags: %s", where, str(w.Tag))
				}
				if w.Min == nil || w.Max == nil || *w.Min > *w.Max {
					add("%s: whitelist min/max invalid for %s", where, str(w.Tag))
				}
			}
		}
	}
	return e
}

// ValidateCatalog 은 받은 드라이버 팩으로 하는 검사다 (EdgeConfigValidator.validate 의 catalog 부분).
// canWrite: 이름 → 팩이 capabilities 에 write 를 선언했는지. 팩이 없는 이름은 검사하지 않는다 (받기 단계가 따로 실패시킨다).
func ValidateCatalog(c *EdgeConfig, canWrite map[string]bool) []string {
	var e []string
	for _, d := range c.Drivers {
		w, ok := canWrite[d.Name]
		if ok && d.WriteAllowed() && !w {
			e = append(e, fmt.Sprintf("drivers[%s]: allowWrite requires write capability", d.Name))
		}
	}
	for _, d := range c.Devices {
		if d.Command == nil || in(connectors, d.Connector) {
			continue
		}
		if w, ok := canWrite[d.Connector]; ok && !w {
			e = append(e, fmt.Sprintf("devices[%s]: driver %s is read-only", d.DeviceID, d.Connector))
		}
	}
	return e
}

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
	nodeIDRe   = regexp.MustCompile(`^[A-Z0-9-]{1,32}$`)
	metricRe   = regexp.MustCompile(`^[a-z0-9_]+(/[a-z0-9_]+)*$`)
	brokerRe   = regexp.MustCompile(`^mqtts://[^:/]+(:\d+)?$`)
	tagTypes   = []string{"BOOLEAN", "INT16", "INT", "DINT", "REAL", "LREAL", "BOOL", "INT32", "INT64", "FLOAT", "DOUBLE", "STRING"}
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

	// DeviceNodes 는 devices[] 항목의 원문 노드다. 커넥터 파일을 그대로 쓰는 데 쓴다 (스펙 02 §6.4).
	DeviceNodes []*yaml.Node `yaml:"-"`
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
			if !in(Profiles, p) && !strings.HasPrefix(p, "vendor-") {
				add("unknown profile %s", p)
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
		if !in(connectors, d.Connector) {
			add("%s: unknown connector %s", where, d.Connector)
			continue
		}
		if c.Profiles != nil && d.Connector != "vendor" && !in(c.Profiles, "conn-"+d.Connector) {
			add("%s: profile conn-%s is not enabled", where, d.Connector)
		}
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

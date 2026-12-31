// Package edgeconfig 는 엣지 설정 번들의 edge-config.yaml (계약 2.0, B16-1) 을 읽고 검증한다.
// 계약 라이브러리의 EdgeConfig / EdgeConfigValidator (Java) 와 같은 키, 같은 규칙, 같은 문구다.
// 프로토콜을 모른다: 프로토콜별 검사는 팩의 schema/connector.schema.json 이 한다 (B16-2·3, internal/connschema).
//
//  1. Structure: apiVersion, 알 수 없는 필드·1.x 필드 (전부 모아서 알려 준다)
//  2. Validate: 공통 검사 + catalog 가 있으면 팩 스키마 검사
package edgeconfig

import (
	"fmt"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/connschema"
)

const (
	APIVersion = "iiot/v2"
	// APIVersionV1 은 1.x 설정이다. 받지 않고 변환 도구로 안내한다.
	APIVersionV1 = "iiot/v1"
	Kind         = "EdgeConfig"
	// VendorConnector: 상용 SW 가 수집을 대신하는 장치의 connector (BundleSpec.VENDOR_CONNECTOR).
	VendorConnector = "vendor"
)

var (
	Rings = []string{"ring-5", "ring-25", "ring-100", "ring-cmd"}
	// Profiles: 계약 2.0 은 수집을 drivers 로만 켠다 (conn-* 없음). 상용 SW 는 vendor-* (BundleSpec.PROFILES).
	Profiles     = []string{"core", "cmd"}
	driverNameRe = regexp.MustCompile(`^[a-z][a-z0-9]{1,15}$`)
	semverRe     = regexp.MustCompile(`^\d+\.\d+\.\d+([-+][0-9A-Za-z.-]+)?$`)
	tiers        = []string{"realtime", "deferred"}
	nodeIDRe     = regexp.MustCompile(`^[A-Z0-9-]{1,32}$`)
	metricRe     = regexp.MustCompile(`^[a-z0-9_]+(/[a-z0-9_]+)*$`)
	brokerRe     = regexp.MustCompile(`^mqtts://[^:/]+(:\d+)?$`)
	tagTypes     = []string{"BOOLEAN", "INT16", "INT", "DINT", "REAL", "LREAL", "BOOL", "INT32", "INT64", "FLOAT", "DOUBLE", "STRING"}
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

// Tag 는 태그 1개다. Addr: 태그 주소 1개 (표기는 드라이버가 정함). Params: 태그별 드라이버 고유 값.
type Tag struct {
	Tag     string                 `yaml:"tag"`
	Type    *string                `yaml:"type"`
	EngUnit *string                `yaml:"engUnit"`
	Addr    *string                `yaml:"addr"`
	Params  map[string]interface{} `yaml:"params"`
}

type Whitelist struct {
	CommandCode *int     `yaml:"commandCode"`
	Tag         *string  `yaml:"tag"`
	Min         *float64 `yaml:"min"`
	Max         *float64 `yaml:"max"`
}

// Command 는 명령 영역이다 (B16-4). Link = commandLinks[].name 중 하나. Base 표기·Params 는 링크가 정한다.
type Command struct {
	Link      *string                `yaml:"link"`
	Base      *string                `yaml:"base"`
	Params    map[string]interface{} `yaml:"params"`
	Whitelist []Whitelist            `yaml:"whitelist"`
}

// Device 는 장치 1대다. Connector = drivers[].name 중 하나 (또는 "vendor").
type Device struct {
	DeviceID       string                 `yaml:"deviceId"`
	Connector      string                 `yaml:"connector"`
	Endpoint       *string                `yaml:"endpoint"`
	ScanIntervalMs *int                   `yaml:"scanIntervalMs"`
	Params         map[string]interface{} `yaml:"params"`
	Tags           []Tag                  `yaml:"tags"`
	Command        *Command               `yaml:"command"`
}

// PackRef 는 팩 참조다 (수집 드라이버 또는 명령 링크). Version 이 없으면 엣지의 ring 태그를 따른다.
type PackRef struct {
	Name    string  `yaml:"name"`
	Version *string `yaml:"version"`
}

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
	APIVersion   string    `yaml:"apiVersion"`
	Kind         string    `yaml:"kind"`
	EdgeNodeID   string    `yaml:"edgeNodeId"`
	GroupID      string    `yaml:"groupId"`
	Ring         string    `yaml:"ring"`
	BrokerURL    string    `yaml:"brokerUrl"`
	Profiles     []string  `yaml:"profiles"`
	Journal      *Journal  `yaml:"journal"`
	Uplink       *Uplink   `yaml:"uplink"`
	Drivers      []PackRef `yaml:"drivers"`
	CommandLinks []PackRef `yaml:"commandLinks"`
	Devices      []Device  `yaml:"devices"`

	// DeviceNodes 는 devices[] 항목의 원문 노드다. 커넥터 파일을 그대로 쓰는 데 쓴다 (스펙 02 §6.4).
	DeviceNodes []*yaml.Node `yaml:"-"`
	// UplinkNode 는 uplink 항목 원문이다. render/uplink.yaml 로 그대로 쓴다 (B02, C03 UPLINK_SETTINGS_FILE).
	UplinkNode *yaml.Node `yaml:"-"`
}

// IsDriverName 은 팩 이름 규칙이다 (BundleSpec.DRIVER_NAME_REGEX, 수집 드라이버·명령 링크 공통).
func IsDriverName(s string) bool { return driverNameRe.MatchString(s) }

func names(refs []PackRef) []string {
	var out []string
	seen := map[string]bool{}
	for _, d := range refs {
		if d.Name != "" && !seen[d.Name] {
			seen[d.Name] = true
			out = append(out, d.Name)
		}
	}
	return out
}

// DriverNames 는 켜진 수집 드라이버 이름이다 (선언 순서, EdgeConfig.driverNames).
func (c *EdgeConfig) DriverNames() []string { return names(c.Drivers) }

// CommandLinkNames 는 켜진 명령 링크 이름이다 (선언 순서, EdgeConfig.commandLinkNames).
func (c *EdgeConfig) CommandLinkNames() []string { return names(c.CommandLinks) }

func find(refs []PackRef, name string) *PackRef {
	for i := range refs {
		if refs[i].Name == name {
			return &refs[i]
		}
	}
	return nil
}

// Driver 는 drivers[] 에서 이름으로 찾는다. 없으면 nil.
func (c *EdgeConfig) Driver(name string) *PackRef { return find(c.Drivers, name) }

// CommandLink 는 commandLinks[] 에서 이름으로 찾는다. 없으면 nil.
func (c *EdgeConfig) CommandLink(name string) *PackRef { return find(c.CommandLinks, name) }

// HasProfile 은 profiles 에 p 가 있는지 본다.
func (c *EdgeConfig) HasProfile(p string) bool { return in(c.Profiles, p) }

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

// DevicesOfLink 는 그 명령 링크를 command.link 로 쓰는 장치들이다.
func (c *EdgeConfig) DevicesOfLink(name string) []Device {
	var out []Device
	for _, d := range c.Devices {
		if d.Command != nil && d.Command.Link != nil && *d.Command.Link == name {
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

// Parse 는 YAML 을 레코드로 읽는다. 타입이 맞지 않으면 오류다. 구조 오류(옛 필드 등)는 Structure 로 먼저 본다.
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

// Check 는 구조 검사 + 레코드 검사를 한 번에 한다 (EdgeConfigValidator.check). catalog 가 nil 이면 팩 검사를 하지 않는다.
func Check(data []byte, expectedEdgeNodeID string, catalog *Catalog) []string {
	if e := Structure(data); len(e) > 0 {
		return e
	}
	c, err := Parse(data)
	if err != nil {
		return []string{err.Error()}
	}
	return Validate(c, expectedEdgeNodeID, catalog)
}

// Validate 는 공통 검사다 (EdgeConfigValidator.validate). 비어 있으면 통과.
// expectedEdgeNodeID 가 비어 있지 않으면 설정의 edgeNodeId 와 같아야 한다 (인증서 CN).
// catalog 가 nil 이 아니면 drivers·commandLinks 가 카탈로그에 있는지, 팩에 스키마가 있는지(D-4),
// 장치가 드라이버 스키마를, 명령이 링크 스키마를 통과하는지도 본다.
func Validate(c *EdgeConfig, expectedEdgeNodeID string, catalog *Catalog) []string {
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
		add("ring must be one of [%s]", strings.Join(Rings, ", "))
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
	var drvCat, lnkCat map[string]*Pack
	if catalog != nil {
		drvCat, lnkCat = catalog.Drivers, catalog.CommandLinks
		if drvCat == nil {
			drvCat = map[string]*Pack{}
		}
		if lnkCat == nil {
			lnkCat = map[string]*Pack{}
		}
	}
	packs("drivers", c.Drivers, drvCat, catalog != nil, &e)
	packs("commandLinks", c.CommandLinks, lnkCat, catalog != nil, &e)
	drivers := map[string]bool{}
	for _, n := range c.DriverNames() {
		drivers[n] = true
	}
	links := map[string]bool{}
	for _, n := range c.CommandLinkNames() {
		links[n] = true
	}
	anyCommand := false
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
		if d.Connector == "" || !(d.Connector == VendorConnector || drivers[d.Connector]) {
			add("%s: connector %s is not in drivers", where, orNull(d.Connector))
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
				add("%s: tag name invalid: %s", where, orNull(t.Tag))
				continue
			}
			if tags[t.Tag] {
				add("%s: duplicate tag %s", where, t.Tag)
			}
			tags[t.Tag] = true
			if t.Type == nil || !in(tagTypes, strings.ToUpper(strings.TrimSpace(*t.Type))) {
				add("%s.tags[%s]: unknown type %s", where, t.Tag, str(t.Type))
			}
		}
		if d.Command != nil {
			anyCommand = true
			cmd := d.Command
			if c.Profiles != nil && !in(c.Profiles, "cmd") {
				add("%s: command requires profile cmd", where)
			}
			if cmd.Link == nil || !links[*cmd.Link] {
				add("%s.command: link %s is not in commandLinks", where, str(cmd.Link))
			}
			if blank(cmd.Base) {
				add("%s.command: base required", where)
			}
			for _, w := range cmd.Whitelist {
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
		if catalog != nil {
			e = append(e, schemaChecks(d, where, drvCat, lnkCat)...)
		}
	}
	if len(links) > 0 && c.Profiles != nil && !in(c.Profiles, "cmd") {
		add("commandLinks requires profile cmd")
	}
	if len(links) > 0 && !anyCommand {
		add("commandLinks declared but no device has a command")
	}
	return e
}

func orNull(s string) string {
	if s == "" {
		return "null"
	}
	return s
}

func packs(what string, refs []PackRef, cat map[string]*Pack, useCat bool, e *[]string) {
	add := func(f string, a ...interface{}) { *e = append(*e, fmt.Sprintf(f, a...)) }
	seen := map[string]bool{}
	for _, r := range refs {
		if !IsDriverName(r.Name) {
			add("%s: name invalid: %s", what, orNull(r.Name))
			continue
		}
		if seen[r.Name] {
			add("%s: duplicate %s", what, r.Name)
		}
		seen[r.Name] = true
		if r.Version != nil && !semverRe.MatchString(*r.Version) {
			add("%s[%s]: version must be semver", what, r.Name)
		}
		if useCat {
			p := cat[r.Name]
			if p == nil {
				add("%s[%s]: not in catalog", what, r.Name)
			} else if p.Schema == nil {
				add("%s[%s]: pack has no schema/connector.schema.json", what, r.Name)
			}
		}
	}
}

// ---- 팩 스키마 검사 (B16-2) ----

// Pack 은 검증에 쓰는 팩 하나다 (PackCatalog.Pack). Schema 가 nil 이면 그 팩에 connector.schema.json 이 없다 (D-4 위반).
type Pack struct {
	Name    string
	Version string
	Schema  *connschema.Schema
}

// Catalog 는 검증에 쓰는 팩 목록이다 (PackCatalog). C15 는 받아서 푼 팩에서 만든다.
type Catalog struct {
	Drivers      map[string]*Pack
	CommandLinks map[string]*Pack
}

// DeviceValue 는 드라이버 스키마가 검사하는 장치 객체다: command 를 빼고, 값이 없는 필드는 넣지 않는다
// (Java NON_NULL 직렬화와 같다).
func DeviceValue(d Device) map[string]interface{} {
	m := map[string]interface{}{}
	if d.DeviceID != "" {
		m["deviceId"] = d.DeviceID
	}
	if d.Connector != "" {
		m["connector"] = d.Connector
	}
	if d.Endpoint != nil {
		m["endpoint"] = *d.Endpoint
	}
	if d.ScanIntervalMs != nil {
		m["scanIntervalMs"] = *d.ScanIntervalMs
	}
	if d.Params != nil {
		m["params"] = d.Params
	}
	if d.Tags != nil {
		tags := make([]interface{}, 0, len(d.Tags))
		for _, t := range d.Tags {
			tm := map[string]interface{}{}
			if t.Tag != "" {
				tm["tag"] = t.Tag
			}
			if t.Type != nil {
				tm["type"] = *t.Type
			}
			if t.EngUnit != nil {
				tm["engUnit"] = *t.EngUnit
			}
			if t.Addr != nil {
				tm["addr"] = *t.Addr
			}
			if t.Params != nil {
				tm["params"] = t.Params
			}
			tags = append(tags, tm)
		}
		m["tags"] = tags
	}
	return m
}

// CommandValue 는 명령 링크 스키마가 검사하는 객체다: {endpoint, base, params, deviceParams}.
// deviceParams 는 장치 params 사본이다 (null 이면 넣지 않는다, EdgeConfigValidator.schemaChecks).
func CommandValue(d Device) map[string]interface{} {
	m := map[string]interface{}{}
	if d.Endpoint != nil {
		m["endpoint"] = *d.Endpoint
	}
	if d.Command != nil {
		if d.Command.Base != nil {
			m["base"] = *d.Command.Base
		}
		if d.Command.Params != nil {
			m["params"] = d.Command.Params
		}
	}
	if d.Params != nil {
		m["deviceParams"] = d.Params
	}
	return m
}

// schemaChecks 는 장치를 드라이버 스키마로, 명령을 링크 스키마로 본다 ({endpoint, base, params, deviceParams}).
func schemaChecks(d Device, where string, drv, lnk map[string]*Pack) []string {
	var e []string
	if p := drv[d.Connector]; d.Connector != "" && p != nil && p.Schema != nil {
		e = append(e, p.Schema.Validate(DeviceValue(d), where)...)
	}
	if d.Command != nil && d.Command.Link != nil {
		if p := lnk[*d.Command.Link]; p != nil && p.Schema != nil {
			e = append(e, p.Schema.Validate(CommandValue(d), where+".command")...)
		}
	}
	return e
}

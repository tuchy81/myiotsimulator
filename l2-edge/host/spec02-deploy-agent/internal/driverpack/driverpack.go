// Package driverpack 은 수집 드라이버 팩(B05 (3), 계약 2.0 B16-5, INTERFACES-v2.3)의 driver.yaml 검사와 팩 형식이다.
// 검사 규칙과 문구는 계약 라이브러리의 com.myiot.contracts.driver.DriverManifestValidator (Java) 와 같다.
// 수집 드라이버는 읽기 전용이라 권한(capabilities) 항목이 없다. 모든 팩은 schema/connector.schema.json 을 낸다 (D-4).
package driverpack

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/connschema"
	"github.com/myiot/iiot-agent/internal/oci"
)

const (
	APIVersion = "iiot/v2"
	Kind       = "EdgeDriver"
	SPIVersion = "2"
	MaxCPUs    = 1.0
	MaxMemory  = int64(1024 * 1024 * 1024)

	RepoPrefix   = "iiot/edge-driver/" // BundleSpec.DRIVER_REPO_PREFIX
	ArtifactType = "application/vnd.iiot.edge.driver.v1"
	LayerType    = "application/vnd.iiot.edge.driver.layer.v1.tar+gzip"
	File         = "driver.yaml"
	// SchemaFile 은 팩 안 커넥터 스키마다 (BundleSpec.CONNECTOR_SCHEMA_FILE, 수집 드라이버·명령 링크 공통, D-4 로 필수).
	SchemaFile = "schema/connector.schema.json"
	// CmdlinkFile 은 명령 링크 팩의 매니페스트 이름이다. 드라이버 저장소에 이것이 있으면 거부한다 (B16-4).
	CmdlinkFile  = "cmdlink.yaml"
	ServicePfx   = "collector-"
	MaxPackBytes = 128 << 20
	// 템플릿 값이 없을 때의 자원 (INTERFACES §1.2)
	DefaultCPUs   = "0.5"
	DefaultMemory = "512m"
)

var (
	nameRe   = regexp.MustCompile(`^[a-z][a-z0-9]{1,15}$`)
	semverRe = regexp.MustCompile(`^\d+\.\d+\.\d+([-+][0-9A-Za-z.-]+)?$`)
)

func IsName(s string) bool    { return nameRe.MatchString(s) }
func Repo(name string) string { return RepoPrefix + name }

type Egress struct {
	Proto string `yaml:"proto" json:"proto"`
	Port  *int   `yaml:"port" json:"port"`
}

type Resources struct {
	CPUs   *string `yaml:"cpus" json:"cpus,omitempty"`
	Memory *string `yaml:"memory" json:"memory,omitempty"`
}

// Review: id 검수 번호, reviewers 코드 리뷰 인원 (수집 드라이버 1 이상, 명령 링크 2 이상).
type Review struct {
	ID        string `yaml:"id" json:"id"`
	Reviewers *int   `yaml:"reviewers" json:"reviewers,omitempty"`
}

// Manifest 는 driver.yaml 이다. YAML 의 "native" 를 NativeLibs 로 읽는다 (Java 와 같다).
type Manifest struct {
	APIVersion string     `yaml:"apiVersion" json:"apiVersion"`
	Kind       string     `yaml:"kind" json:"kind"`
	Name       string     `yaml:"name" json:"name"`
	Version    string     `yaml:"version" json:"version"`
	SPIVersion string     `yaml:"spiVersion" json:"spiVersion"`
	MinHostVer string     `yaml:"minHostVer" json:"minHostVer,omitempty"`
	Maker      string     `yaml:"maker" json:"maker,omitempty"`
	Mode       string     `yaml:"mode" json:"mode"`
	Egress     []Egress   `yaml:"egress" json:"egress,omitempty"`
	Resources  *Resources `yaml:"resources" json:"resources,omitempty"`
	NativeLibs *bool      `yaml:"native" json:"native,omitempty"`
	Review     *Review    `yaml:"review" json:"review,omitempty"`
}

// CPUs, Memory: 템플릿 변수 값 (없으면 0.5, 512m).
func (m *Manifest) CPUs() string {
	if m.Resources != nil && m.Resources.CPUs != nil && *m.Resources.CPUs != "" {
		return *m.Resources.CPUs
	}
	return DefaultCPUs
}

func (m *Manifest) Memory() string {
	if m.Resources != nil && m.Resources.Memory != nil && *m.Resources.Memory != "" {
		return *m.Resources.Memory
	}
	return DefaultMemory
}

// Parse 는 driver.yaml 을 읽는다. cpus 가 숫자로 적혀도 문자열로 받는다.
func Parse(b []byte) (*Manifest, error) {
	var m Manifest
	if err := yaml.Unmarshal(b, &m); err != nil {
		return nil, fmt.Errorf("driver.yaml: %w", err)
	}
	return &m, nil
}

// Validate 는 오류 목록을 돌려준다. hostVer 가 비면 minHostVer 검사를 생략하고, expectedName 이 비면 이름 일치를 보지 않는다.
func Validate(m *Manifest, expectedName, hostVer string) []string {
	if m == nil {
		return []string{"empty driver.yaml"}
	}
	var e []string
	add := func(f string, a ...interface{}) { e = append(e, fmt.Sprintf(f, a...)) }
	if m.APIVersion != APIVersion {
		add("apiVersion must be %s", APIVersion)
	}
	if m.Kind != Kind {
		add("kind must be %s", Kind)
	}
	Common(&e, m.Name, expectedName, m.Version, m.Egress, m.NativeLibs)
	if m.SPIVersion != SPIVersion {
		add("spiVersion %s not supported (want %s)", orNull(m.SPIVersion), SPIVersion)
	}
	if m.MinHostVer != "" && hostVer != "" && CompareSemver(hostVer, m.MinHostVer) < 0 {
		add("minHostVer %s > collector-host %s", m.MinHostVer, hostVer)
	}
	if m.Mode != "poll" && m.Mode != "subscribe" {
		add("mode must be poll|subscribe")
	}
	if m.Resources != nil {
		if m.Resources.CPUs != nil {
			f, err := strconv.ParseFloat(strings.TrimSpace(*m.Resources.CPUs), 64)
			if err != nil {
				add("resources.cpus invalid")
			} else if f > MaxCPUs {
				add("resources.cpus exceeds %.1f", MaxCPUs)
			}
		}
		if m.Resources.Memory != nil {
			b := MemoryBytes(*m.Resources.Memory)
			if b < 0 {
				add("resources.memory invalid")
			} else if b > MaxMemory {
				add("resources.memory exceeds 1g")
			}
		}
	}
	ReviewCheck(&e, m.Review, 1, "")
	return e
}

func orNull(s string) string {
	if s == "" {
		return "null"
	}
	return s
}

// ReviewCheck 는 review.id 와 review.reviewers ≥ min 을 본다. suffix 는 문구 꼬리 (명령 링크 " for a command link").
func ReviewCheck(e *[]string, r *Review, min int, suffix string) {
	if r == nil || strings.TrimSpace(r.ID) == "" {
		*e = append(*e, "review.id required")
	} else if r.Reviewers == nil || *r.Reviewers < min {
		*e = append(*e, fmt.Sprintf("review.reviewers must be >= %d%s", min, suffix))
	}
}

// Common 은 수집 드라이버·명령 링크 공통 항목 검사다 (DriverManifestValidator.common).
func Common(e *[]string, name, expectedName, version string, egress []Egress, native *bool) {
	add := func(f string, a ...interface{}) { *e = append(*e, fmt.Sprintf(f, a...)) }
	if !IsName(name) {
		add("name invalid: %s", orNull(name))
	} else if expectedName != "" && expectedName != name {
		add("name %s does not match %s", name, expectedName)
	}
	if !semverRe.MatchString(version) {
		add("version must be semver: %s", orNull(version))
	}
	for _, g := range egress {
		if g.Proto != "tcp" && g.Proto != "udp" {
			add("egress proto must be tcp|udp")
		}
		if g.Port == nil {
			add("egress port invalid: null")
		} else if *g.Port < 1 || *g.Port > 65535 {
			add("egress port invalid: %d", *g.Port)
		}
	}
	if native != nil && *native {
		add("native libraries are not allowed")
	}
}

// PackSchema 는 팩의 schema/connector.schema.json 을 읽고 프로파일 v1 을 지키는지 본다 (D-4: 없으면 오류).
func PackSchema(files []oci.BundleFile) (*connschema.Schema, error) {
	raw := oci.FindFile(files, SchemaFile)
	if raw == nil {
		return nil, fmt.Errorf("pack has no %s (required, D-4)", SchemaFile)
	}
	return connschema.Parse(raw)
}

// MemoryBytes: "512m", "1g", "768M", "1024k", "1073741824" → 바이트. 형식 오류는 -1.
func MemoryBytes(s string) int64 {
	t := strings.ToLower(strings.TrimSpace(s))
	t = strings.TrimSuffix(t, "b")
	mul := 1.0
	switch {
	case strings.HasSuffix(t, "k"):
		mul = 1024
	case strings.HasSuffix(t, "m"):
		mul = 1024 * 1024
	case strings.HasSuffix(t, "g"):
		mul = 1024 * 1024 * 1024
	}
	if mul > 1 {
		t = t[:len(t)-1]
	}
	f, err := strconv.ParseFloat(t, 64)
	if err != nil {
		return -1
	}
	return int64(f * mul)
}

// CompareSemver 는 a<b 이면 음수. 꼬리표(-rc 등)는 무시한다 (Java 와 같다). 숫자가 아니면 0 으로 읽는다.
func CompareSemver(a, b string) int {
	part := func(v string) []int {
		v = strings.TrimPrefix(v, "v")
		if i := strings.IndexAny(v, "-+"); i >= 0 {
			v = v[:i]
		}
		out := make([]int, 3)
		for i, p := range strings.Split(v, ".") {
			if i < 3 {
				out[i], _ = strconv.Atoi(p)
			}
		}
		return out
	}
	x, y := part(a), part(b)
	for i := 0; i < 3; i++ {
		if x[i] != y[i] {
			if x[i] < y[i] {
				return -1
			}
			return 1
		}
	}
	return 0
}

// Denylist 는 공통 번들의 config/driver-denylist.yaml 이다 (INTERFACES §1.2).
type Denylist struct {
	Digests []string `yaml:"digests"`
}

func ParseDenylist(b []byte) (map[string]bool, error) {
	out := map[string]bool{}
	if len(b) == 0 {
		return out, nil
	}
	var d Denylist
	if err := yaml.Unmarshal(b, &d); err != nil {
		return nil, fmt.Errorf("driver-denylist.yaml: %w", err)
	}
	for _, x := range d.Digests {
		out[strings.TrimSpace(x)] = true
	}
	return out, nil
}

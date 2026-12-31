// Package cmdlinkpack 은 명령 링크 팩(B16-4, INTERFACES-v2.3 §3)의 cmdlink.yaml 검사와 팩 형식이다.
// 검사 규칙과 문구는 계약 라이브러리의 com.myiot.contracts.cmdlink.CommandLinkManifestValidator (Java) 와 같다.
// 서명은 수집 드라이버와 같은 드라이버 서명 키(D-7)이고, 쓰기 코드와 읽기 코드의 경계는 kind·저장소·review.reviewers ≥ 2 다.
package cmdlinkpack

import (
	"fmt"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/driverpack"
)

const (
	APIVersion   = "iiot/v2"
	Kind         = "EdgeCommandLink"
	SPIVersion   = "1"
	MinReviewers = 2

	RepoPrefix   = "iiot/edge-cmdlink/" // BundleSpec.CMDLINK_REPO_PREFIX
	ArtifactType = "application/vnd.iiot.edge.cmdlink.v1"
	LayerType    = "application/vnd.iiot.edge.cmdlink.layer.v1.tar+gzip"
	File         = "cmdlink.yaml"
	MaxPackBytes = 128 << 20
	// Service 는 명령 링크를 올리는 C04 서비스 이름이다 (BundlePolicy.CMD_SERVICE).
	Service = "cmd"
)

func Repo(name string) string { return RepoPrefix + name }

// Manifest 는 cmdlink.yaml 이다. YAML 의 "native" 를 NativeLibs 로 읽는다.
type Manifest struct {
	APIVersion string              `yaml:"apiVersion" json:"apiVersion"`
	Kind       string              `yaml:"kind" json:"kind"`
	Name       string              `yaml:"name" json:"name"`
	Version    string              `yaml:"version" json:"version"`
	SPIVersion string              `yaml:"spiVersion" json:"spiVersion"`
	MinCmdVer  string              `yaml:"minCmdVer" json:"minCmdVer,omitempty"`
	Maker      string              `yaml:"maker" json:"maker,omitempty"`
	Egress     []driverpack.Egress `yaml:"egress" json:"egress,omitempty"`
	NativeLibs *bool               `yaml:"native" json:"native,omitempty"`
	Review     *driverpack.Review  `yaml:"review" json:"review,omitempty"`
}

func Parse(b []byte) (*Manifest, error) {
	var m Manifest
	if err := yaml.Unmarshal(b, &m); err != nil {
		return nil, fmt.Errorf("cmdlink.yaml: %w", err)
	}
	return &m, nil
}

// Validate: cmdVer 는 번들이 고정한 cmd(C04) 버전 (비면 minCmdVer 검사 생략). expectedName 이 비면 이름 일치를 보지 않는다.
func Validate(m *Manifest, expectedName, cmdVer string) []string {
	if m == nil {
		return []string{"empty cmdlink.yaml"}
	}
	var e []string
	add := func(f string, a ...interface{}) { e = append(e, fmt.Sprintf(f, a...)) }
	if m.APIVersion != APIVersion {
		add("apiVersion must be %s", APIVersion)
	}
	if m.Kind != Kind {
		add("kind must be %s", Kind)
	}
	driverpack.Common(&e, m.Name, expectedName, m.Version, m.Egress, m.NativeLibs)
	if m.SPIVersion != SPIVersion {
		sv := m.SPIVersion
		if sv == "" {
			sv = "null"
		}
		add("spiVersion %s not supported (want %s)", sv, SPIVersion)
	}
	if m.MinCmdVer != "" && cmdVer != "" && driverpack.CompareSemver(cmdVer, m.MinCmdVer) < 0 {
		add("minCmdVer %s > cmd %s", m.MinCmdVer, cmdVer)
	}
	driverpack.ReviewCheck(&e, m.Review, MinReviewers, " for a command link")
	return e
}
